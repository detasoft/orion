#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checks_the_launch_id_as_a_complete_argument() {
        let expected = b"10010203-0405-0607-0809-0a0b0c0d0e0f";
        assert!(matches_launch_id(
            b"/opt/orion/agentd\0--launch-id\x0010010203-0405-0607-0809-0a0b0c0d0e0f\0",
            expected,
        ));
        assert!(!matches_launch_id(
            b"agentd\0--label\x0010010203-0405-0607-0809-0a0b0c0d0e0f\0",
            expected,
        ));
        assert!(!matches_launch_id(
            b"agentd\0--launch-id\x0010010203-0405-0607-0809-0a0b0c0d0e0f-extra\0",
            expected,
        ));
        assert!(!matches_launch_id(
            b"agentd\0--launch-id\x0010010203-0405-0607-0809-0a0b0c0d0e0f\0--launch-id\0different\0",
            expected,
        ));
    }
}
use std::ffi::OsString;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::thread;
use std::time::Duration;

const GONE: u8 = 3;
const UNSAFE: u8 = 79;
const MISMATCH: u8 = 80;
const SIGNAL_FAILED: u8 = 81;
const UNAVAILABLE: u8 = 82;
const MAX_RECORD: u64 = 16 * 1024;

type Result<T> = std::result::Result<T, u8>;

pub(crate) fn run(arguments: Vec<OsString>) -> u8 {
    match execute(&arguments) {
        Ok(()) => 0,
        Err(status) => status,
    }
}

fn execute(args: &[OsString]) -> Result<()> {
    let [mode, pid, launch, executable, start, lock, record] = args else {
        return Err(64);
    };
    let pid = pid
        .to_str()
        .and_then(|value| value.parse::<i32>().ok())
        .filter(|value| *value > 0)
        .ok_or(64_u8)?;
    let mode = mode.to_str().ok_or(64_u8)?;
    if !matches!(
        mode,
        "observe" | "prove" | "inspect" | "term" | "kill" | "live"
    ) || launch.is_empty()
        || !Path::new(executable).is_absolute()
    {
        return Err(64);
    }
    let observe = mode == "observe";
    let live = mode == "live";
    let mut input = Vec::new();
    if !live {
        io::stdin()
            .take(2 * MAX_RECORD + 2)
            .read_to_end(&mut input)
            .map_err(|_| UNAVAILABLE)?;
    }
    let (lock_bytes, record_bytes) = if live {
        (&[][..], &[][..])
    } else {
        let separator = input.iter().position(|value| *value == 0).ok_or(64_u8)?;
        let (lock_bytes, record_bytes) = (&input[..separator], &input[separator + 1..]);
        if lock_bytes.is_empty()
            || lock_bytes.len() as u64 > MAX_RECORD
            || record_bytes.len() as u64 > MAX_RECORD
            || !Path::new(lock).is_absolute()
            || (!record.is_empty() && !Path::new(record).is_absolute())
        {
            return Err(64);
        }
        (lock_bytes, record_bytes)
    };

    let fd = open_process(pid)?;
    let proc = PathBuf::from(format!("/proc/{pid}"));
    let mut attempt = 0;
    let token = loop {
        let checked = (|| {
            let token = start_token(&proc)?;
            if !observe && token.as_bytes() != start.as_bytes() {
                return Err(GONE);
            }
            if fs::read_link(proc.join("exe")).map_err(|_| UNAVAILABLE)? != Path::new(executable)
                || !matches_launch_id(
                    &read_bounded(
                        File::open(proc.join("cmdline")).map_err(|_| UNAVAILABLE)?,
                        MAX_RECORD,
                    )?,
                    launch.as_bytes(),
                )
            {
                return Err(MISMATCH);
            }
            if !live {
                let state = safe_file(Path::new(lock), lock_bytes)?;
                if !record.is_empty() {
                    safe_file(Path::new(record), record_bytes)?;
                }
                if !owns_lock(&proc, pid, &state)? {
                    return Err(MISMATCH);
                }
                let current = safe_file(Path::new(lock), lock_bytes)?;
                if !same_file(&state, &current) {
                    return Err(MISMATCH);
                }
            }
            if exited(&fd)? {
                return Err(GONE);
            }
            Ok(token)
        })();
        match checked {
            Ok(token) => break token,
            Err(status) => {
                if exited(&fd)? {
                    return Err(GONE);
                }
                attempt += 1;
                if attempt == 3 || !matches!(status, MISMATCH | UNAVAILABLE) {
                    return Err(status);
                }
                thread::sleep(Duration::from_millis(25));
            }
        }
    };
    match mode {
        "observe" => println!("{token}\n{}", Path::new(executable).display()),
        "inspect" => io::stdout()
            .write_all(record_bytes)
            .map_err(|_| UNAVAILABLE)?,
        "term" => send_signal(&fd, libc::SIGTERM)?,
        "kill" => send_signal(&fd, libc::SIGKILL)?,
        _ => (),
    }
    Ok(())
}

fn matches_launch_id(cmdline: &[u8], expected: &[u8]) -> bool {
    let mut matches = 0;
    let mut args = cmdline.split(|value| *value == 0).skip(1);
    while let Some(arg) = args.next() {
        if arg == b"--launch-id" {
            if args.next() != Some(expected) {
                return false;
            }
            matches += 1;
        }
    }
    matches == 1
}

fn start_token(proc: &Path) -> Result<String> {
    let stat = fs::read_to_string(proc.join("stat")).map_err(|_| UNAVAILABLE)?;
    let (_, rest) = stat.rsplit_once(") ").ok_or(UNAVAILABLE)?;
    let mut fields = rest.split_whitespace();
    if matches!(fields.next(), Some("Z" | "X")) {
        return Err(GONE);
    }
    Ok(fields.nth(18).ok_or(UNAVAILABLE)?.to_owned())
}

fn open_process(pid: i32) -> Result<OwnedFd> {
    let fd = unsafe { libc::syscall(libc::SYS_pidfd_open, pid, 0_u32) };
    if fd < 0 {
        return Err(
            if io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH) {
                GONE
            } else {
                UNAVAILABLE
            },
        );
    }
    Ok(unsafe { OwnedFd::from_raw_fd(fd as i32) })
}

fn exited(fd: &OwnedFd) -> Result<bool> {
    let mut poll = libc::pollfd {
        fd: fd.as_raw_fd(),
        events: libc::POLLIN,
        revents: 0,
    };
    match unsafe { libc::poll(&mut poll, 1, 0) } {
        0 => Ok(false),
        1 => Ok(poll.revents & (libc::POLLIN | libc::POLLHUP) != 0),
        _ => Err(UNAVAILABLE),
    }
}

fn send_signal(fd: &OwnedFd, signal: i32) -> Result<()> {
    let status = unsafe {
        libc::syscall(
            libc::SYS_pidfd_send_signal,
            fd.as_raw_fd(),
            signal,
            std::ptr::null::<libc::siginfo_t>(),
            0_u32,
        )
    };
    if status == 0 {
        return Ok(());
    }
    let error = io::Error::last_os_error();
    if error.raw_os_error() == Some(libc::ESRCH) {
        return Err(GONE);
    }
    eprintln!("session-host: {error}");
    Err(SIGNAL_FAILED)
}

fn safe_file(path: &Path, expected: &[u8]) -> Result<fs::Metadata> {
    let uid = unsafe { libc::geteuid() };
    let parent = path.parent().ok_or(UNSAFE)?;
    let parent = fs::symlink_metadata(parent).map_err(|_| UNSAFE)?;
    if !parent.is_dir() || parent.uid() != uid || parent.mode() & 0o7777 != 0o700 {
        return Err(UNSAFE);
    }
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
        .map_err(|_| UNSAFE)?;
    let metadata = file.metadata().map_err(|_| UNSAFE)?;
    if !metadata.is_file()
        || metadata.uid() != uid
        || metadata.mode() & 0o7777 != 0o600
        || metadata.len() > MAX_RECORD
    {
        return Err(UNSAFE);
    }
    if read_bounded(file, MAX_RECORD)? != expected {
        return Err(MISMATCH);
    }
    Ok(metadata)
}

fn read_bounded(file: File, limit: u64) -> Result<Vec<u8>> {
    let mut bytes = Vec::new();
    file.take(limit + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| UNAVAILABLE)?;
    if bytes.len() as u64 > limit {
        return Err(UNSAFE);
    }
    Ok(bytes)
}

fn same_file(left: &fs::Metadata, right: &fs::Metadata) -> bool {
    left.dev() == right.dev() && left.ino() == right.ino()
}

fn owns_lock(proc: &Path, pid: i32, expected: &fs::Metadata) -> Result<bool> {
    let descriptors = fs::read_dir(proc.join("fd")).map_err(|_| UNAVAILABLE)?;
    let owner = pid.to_string();
    for entry in descriptors.flatten() {
        let Ok(metadata) = fs::metadata(entry.path()) else {
            continue;
        };
        if !same_file(expected, &metadata) {
            continue;
        }
        let Ok(info) = fs::read_to_string(proc.join("fdinfo").join(entry.file_name())) else {
            continue;
        };
        if info.lines().any(|line| {
            let mut fields = line.split_whitespace();
            fields.next() == Some("lock:")
                && fields.nth(1) == Some("POSIX")
                && fields.nth(1) == Some("WRITE")
                && fields.next() == Some(owner.as_str())
        }) {
            return Ok(true);
        }
    }
    Ok(false)
}
