use std::process::ExitCode;

use orion_session_host::cli::{self, Command};
use orion_session_host::platform::{self, PlatformKind};
use orion_session_host::protocol::{CONTROL_VERSION, JOURNAL_VERSION};

#[cfg(target_os = "linux")]
mod agentd_process;

const USAGE: &str = "\
Usage:
  session-host --session-id ID --start-command-id ID --session-dir PATH --cwd PATH [OPTIONS] -- COMMAND [ARG...]

Required:
  --session-id ID              Stable session identifier
  --start-command-id ID        START_SESSION command identifier
  --session-dir PATH           Session metadata, journal, and control directory
  --cwd PATH                   Child working directory

Options:
  --cols NUMBER                Initial terminal columns (default: 160)
  --rows NUMBER                Initial terminal rows (default: 50)
  --term VALUE                 TERM value (default: xterm-256color)
  --colorterm VALUE            Optional COLORTERM value
  --sandbox-policy PATH        Filesystem sandbox policy
  --journal-segment-bytes N    Journal segment size (default: 67108864)
  --journal-max-bytes N        Total journal size limit (default: 1073741824)
  -h, --help                   Print help
  -V, --version                Print version
";

fn main() -> ExitCode {
    #[cfg(target_os = "linux")]
    {
        let mut args = std::env::args_os().skip(1);
        if args.next().is_some_and(|arg| arg == "agentd-process") {
            return ExitCode::from(agentd_process::run(args.collect()));
        }
    }
    match cli::parse(std::env::args_os()) {
        Ok(Command::Help) => {
            print!("{USAGE}");
            ExitCode::SUCCESS
        }
        Ok(Command::Version) => {
            let platform = match platform::current() {
                PlatformKind::Unix => "unix",
                PlatformKind::Windows => "windows",
            };
            println!(
                "session-host {} journal-v{} control-v{} {platform}",
                env!("CARGO_PKG_VERSION"),
                JOURNAL_VERSION,
                CONTROL_VERSION
            );
            ExitCode::SUCCESS
        }
        Ok(Command::Run(options)) => match platform::run(options) {
            Ok(()) => ExitCode::SUCCESS,
            Err(error) => {
                eprintln!("session-host: {error}");
                ExitCode::from(70)
            }
        },
        Err(error) => {
            eprintln!("session-host: {error}\n\n{USAGE}");
            ExitCode::from(64)
        }
    }
}
