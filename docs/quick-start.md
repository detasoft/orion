# Quick Start: Run Orion from a release archive

Install Orion locally, enroll an administrator, and use SSH to clone and
push to a GitHub repository through Orion. The archive includes Java. You
need Bash, Git, OpenSSH, curl, jq, tar, and shasum on the machine where you
run the commands.

## 1. Install the archive

In [Orion releases](https://github.com/detasoft/orion/releases), choose the
`orion-<version>-<os>-<arch>.tar.gz` asset for your host. Download it and its
matching `.sha256` file into the same directory. If no asset matches your
host, stop here.

```bash
archive='orion-<version>-<os>-<arch>.tar.gz'  # Replace with the downloaded filename.
shasum -a 256 -c "$archive.sha256" &&
  mkdir -p "$HOME/orion-quickstart/install" &&
  tar -xzf "$archive" -C "$HOME/orion-quickstart/install"
cd "$HOME/orion-quickstart"
./install/orion/runtime/bin/java -version
./install/orion/bin/orion --help
```

Expect the checksum to report `OK`, Java to report version 21, and the
launcher to print help. Use a fresh directory for this walkthrough.

## 2. Configure and initialize Orion

Create a loopback-only configuration and keep the state outside the
extracted installation:

```bash
umask 077
export ORION_ROOT="$PWD/state"
mkdir -p "$ORION_ROOT"
cat > orion.toml <<'TOML'
[bootstrap]
baseDir = "env:ORION_ROOT"

[bootstrap.configuration]
location = "local:orion"
ref = "refs/heads/main"
path = "orion.xml"

[bootstrap.keyMaterial]
location = "local:orion"
ref = "refs/heads/main"
path = "material.p12"
password = "env:ORION_KEY_MATERIAL_PASSWORD"

[storage]
location = "repos"

[transport]
defaultAddress = "127.0.0.1"

[transport.git]
enabled = false

[transport.http]
port = 8000

[transport.ssh]
port = 8022
TOML
read -rs -p 'New key-material password: ' ORION_KEY_MATERIAL_PASSWORD
printf '\n'
export ORION_KEY_MATERIAL_PASSWORD
./install/orion/bin/orion run --create-if-missing --config "$PWD/orion.toml"
```

Keep the server running in this terminal. The first launch initializes the
configuration repository and protected key store, starts HTTP on port 8000
and SSH on port 8022, and prints a one-time `ROOT PASSWORD`. Save the
key-material password separately. You need it on every start. The generated
root password is used only for the enrollment below.

On subsequent starts, omit `--create-if-missing`. Orion then requires both
`orion.xml` and the key store to exist.

## 3. Enroll a root SSH key

In another Bash terminal:

```bash
cd "$HOME/orion-quickstart"
set -o pipefail
ssh-keygen -t ed25519 -f "$PWD/admin-key" -C orion-quickstart-admin
ssh -i "$PWD/admin-key" -o IdentitiesOnly=yes \
  -o PreferredAuthentications=publickey,keyboard-interactive \
  -o PasswordAuthentication=no -p 8022 root@127.0.0.1 enroll-key
```

On the first connection, confirm you are connecting to your local instance
and save its host key when prompted. Enter Orion's one-time root password
and select the offered key. Open a new connection to issue an admin token:

```bash
orion_token=$(ssh -i "$PWD/admin-key" -o IdentitiesOnly=yes \
  -o PreferredAuthentications=publickey -p 8022 root@127.0.0.1 issue-token 1800)

orion_api() {
  local path=$1
  shift
  curl --fail-with-body --silent --show-error \
    -H @<(printf 'Authorization: Bearer %s\n' "$orion_token") \
    "$@" "http://127.0.0.1:8000/api/admin/$path"
}
orion_api users | jq -e '.users | any(.id == "root")'
```

Expect `true`. If the token expires while following the guide, issue a new
one with the same SSH command.

## 4. Connect a GitHub upstream

Use a disposable GitHub repository with an initial commit on `main`.
Create a [GitHub personal access token][github-pat] for that repository with
read and write access to its contents. Orion sends it to GitHub over HTTPS.
Git clients authenticate to Orion with their own SSH keys.

```bash
upstream='https://github.com/OWNER/REPOSITORY.git'
github_user='YOUR_GITHUB_USERNAME'
revision=$(orion_api proxies | jq -er '.revision')
read -rs -p 'GitHub token: ' github_pat
printf '\n'
printf '%s' "$github_pat" |
  jq -Rs --arg revision "$revision" --arg upstream "$upstream" --arg username "$github_user" \
    '{action:"create", scope:"system", alias:"github-demo", revision:$revision,
      upstream:$upstream, ref:"refs/heads/main", credentialKind:"PASSWORD",
      username:$username, credential:.}' |
  orion_api proxies -H 'Content-Type: application/json' --data-binary @- |
  jq -e 'select(.status == "saved") | .alias | {endpoint, status}'
unset github_pat
```

Expect endpoint `/r/proxy/system/github-demo.git` and proxy status
`success`. Resolve any upstream error before continuing. On HTTP 409,
reload the revision and retry the request after checking that the alias
does not already exist. Keep the GitHub token out of the upstream URL and
shell history.

Create a separate SSH identity with read and write access to this proxy's
`main` branch:

```bash
ssh-keygen -t ed25519 -f "$PWD/writer-key" -C orion-quickstart-writer
jq -n --rawfile key "$PWD/writer-key.pub" \
  '{id:"quickstart-writer", email:"writer@example.test", publicKey:($key | rtrimstr("\n")),
    repositories:[{repository:"proxy/system/github-demo", branch:"main",
                   readWrite:true}]}' |
  orion_api users -H 'Content-Type: application/json' --data-binary @- |
  jq -e '.status == "ok"'
```

Expect `true`. The branch grant uses the short branch name.

## 5. Clone, push, and fetch through Orion

```bash
export GIT_SSH_COMMAND="ssh -o IdentitiesOnly=yes -i '$PWD/writer-key'"
remote='ssh://quickstart-writer@127.0.0.1:8022/proxy/system/github-demo.git'
git clone --branch main "$remote" checkout
git -C checkout -c user.name='Orion Quick Start' -c user.email=writer@example.test \
  commit --allow-empty -m 'Verify push through Orion'
git -C checkout push origin HEAD:refs/heads/main
git -C checkout fetch origin refs/heads/main
expected=$(git -C checkout rev-parse HEAD)
test "$expected" = "$(git -C checkout rev-parse FETCH_HEAD)"
printf 'Pushed commit: %s\n' "$expected"
```

Expect clone, push, and fetch to succeed and the SHA comparison to match.
Confirm on GitHub that `main` points to the printed commit. If GitHub
protects the branch, use a disposable branch and change the proxy ref,
branch grant, clone, push, and fetch commands together.

## 6. Restart and verify access

In the server terminal, stop Orion with Ctrl-C and wait for it to exit.
Start it again in the same directory with the same configuration and
key-material password:

```bash
./install/orion/bin/orion run --config "$PWD/orion.toml"
```

There should be no new root password. From the client terminal:

```bash
git -C checkout fetch origin refs/heads/main
test "$expected" = "$(git -C checkout rev-parse FETCH_HEAD)"
```

Expect the saved SSH host key to be accepted and the SHA to match if the
upstream branch has stayed unchanged. Before moving a deployment, read
the [backup and restore guide](key-material-backup-and-restore.md).

## Verification scope

An earlier version of this walkthrough passed a first start and a restart
on Linux ARM64 in Docker using the archive built from `b1e7f788`.
SSH enrollment was verified in the earlier installation run.
On the same build, a private GitHub upstream was cloned, pushed and
fetched via Orion. The upstream and fetched SHAs matched, and access
survived restart. See the [installation record][install-result] and
[GitHub proxy record][proxy-result].

The public download and exact command sequence against a published
release asset have not been verified. This walkthrough does not establish
support for other platforms or in-place upgrades.

[github-pat]: https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/managing-your-personal-access-tokens
[install-result]: ../tasks/0008-verify-install-recovery.done
[proxy-result]: ../tasks/0007-verify-github-proxy.done
