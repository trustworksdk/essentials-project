#!/usr/bin/env bash
# =============================================================================
# Host credential channel check — runs as postAttachCommand on every attach
# =============================================================================
# VS Code's Dev Containers extension gives a running container the HOST's
# credentials by default: it copies the host ~/.gitconfig, installs a git (and
# Docker) credential helper that asks the host over an IPC socket, forwards the
# host's ssh-agent, and the VS Code Git extension's askpass socket can answer
# with the host's GitHub sign-in. Any process in the container — Claude, or a
# hijacked npm/PyPI package — could then push to every repository the developer
# can reach, and the egress firewall allows github.com.
#
# devcontainer.json turns off what has a setting (customizations.vscode.settings
# and remoteEnv). This script reports what is still there, in two kinds:
#
#   WARNING  a channel a setting closes (the config predates the settings), or
#            an ssh-agent socket whose agent holds keys
#   note     what every VS Code Dev Container has and no setting removes: the
#            extension's IPC socket and helper scripts, and a forwarded
#            ssh-agent that holds no keys
#
# It looks at environment variables, file names under /tmp, and git/Docker
# config, and never prints a credential. It talks to two sockets:
#   - each ssh-agent's: `ssh-add -l` lists the public key fingerprints the agent
#     holds, because an empty agent signs nothing and one with keys is the real
#     exposure;
#   - the Dev Containers IPC socket: it asks the extension's helper for a saved
#     login, as any process here could, for github.com and each host this
#     repository's remotes name — each host once per container (the first
#     attach after a rebuild, or after a remote is added; --probe asks all
#     again). Later attaches repeat the last answers. A fine-grained GitHub
#     token (github_pat_…) is what fetch-marketplaces.sh needs on the host,
#     so it gets one line in the note; any other login that comes back
#     prints an INFO guide to replacing it on the host. Only the password's
#     prefix is looked at; the answer is never printed or stored. A host with
#     no stored login may open a sign-in window.
#   bash .devcontainer/scripts/check-host-credentials.sh [--probe]
#
#   HOST_CREDENTIALS_CHECK=warn    (default) print the warning or the note,
#                                  exit 0 — the container starts normally
#   HOST_CREDENTIALS_CHECK=strict  as warn, but a WARNING exits 1, so VS Code
#                                  shows the postAttachCommand as failed (a
#                                  note alone still exits 0)
#   HOST_CREDENTIALS_CHECK=off     skip the check
#
#   HOST_CREDENTIALS_UNLINK=on     after the checks above, delete the two host
#                                  channels' socket files so a process here
#                                  cannot find them by name: the Dev Containers
#                                  IPC socket with its client helper script, and
#                                  the forwarded ssh-agent socket. The listeners
#                                  keep running, so VS Code keeps working. Never
#                                  touched: VS Code's own sockets (vscode-ipc-*,
#                                  which the terminal and the `code` command
#                                  need), the extension's server script, the Git
#                                  extension's socket. Deleting the whole of
#                                  /tmp breaks the window until a reload.
#                                  Defence in depth, not a boundary: a reconnect
#                                  or window reload makes new sockets (deleted
#                                  again on the next attach), and a process
#                                  running as this user can still reach a
#                                  listener through the VS Code process itself
#                                  (ptrace).
#   HOST_CREDENTIALS_UNLINK=off    (default) delete nothing
#
# Set the mode in devcontainer.json → remoteEnv. Run it by hand any time:
#   bash .devcontainer/scripts/check-host-credentials.sh
#
# Test seams: HOST_CREDENTIALS_CHECK_TMPDIR replaces /tmp (tests never look at
# this machine's real sockets); HOST_CREDENTIALS_CHECK_SSH_ADD replaces ssh-add;
# HOST_CREDENTIALS_CHECK_NODE replaces the node that runs the helper. The probe's
# marker is $HOME/.local/state/devcontainer-generator/host-credential-probe.
# git and Docker config are found the usual way (HOME, GIT_CONFIG_GLOBAL,
# GIT_CONFIG_NOSYSTEM, DOCKER_CONFIG).
# =============================================================================
set -uo pipefail

probe_now=0
case "${1:-}" in
    "") ;;
    --probe) probe_now=1 ;;
    *) echo "check-host-credentials: unknown option '$1' (use --probe)" >&2; exit 2 ;;
esac

mode="${HOST_CREDENTIALS_CHECK:-warn}"
case "$mode" in
    off) exit 0 ;;
    warn|strict) ;;
    *) echo "check-host-credentials: unknown HOST_CREDENTIALS_CHECK='$mode' — using warn" >&2; mode=warn ;;
esac

unlink_on=0
case "${HOST_CREDENTIALS_UNLINK:-off}" in
    on) unlink_on=1 ;;
    off|"") ;;
    *) echo "check-host-credentials: unknown HOST_CREDENTIALS_UNLINK='${HOST_CREDENTIALS_UNLINK}' — deleting nothing" >&2 ;;
esac
removed=()    # socket and helper files deleted under HOST_CREDENTIALS_UNLINK=on
# drop <path> — delete one socket or regular file this user owns (never a link
# or a directory); records it in removed. A no-op unless HOST_CREDENTIALS_UNLINK=on.
drop() {
    [ "$unlink_on" = 1 ] || return 1
    [ -L "$1" ] && return 1
    { [ -S "$1" ] || [ -f "$1" ]; } && [ -O "$1" ] || return 1
    local x; for x in "${removed[@]}"; do [ "$x" = "$1" ] && return 0; done
    rm -f -- "$1" 2>/dev/null && [ ! -e "$1" ] && removed+=("$1")
}

TMP_ROOT="${HOST_CREDENTIALS_CHECK_TMPDIR:-/tmp}"
SSH_ADD="${HOST_CREDENTIALS_CHECK_SSH_ADD:-ssh-add}"
warnings=()   # WARNING: a setting closes it, or an agent holds keys
notes=()      # every VS Code Dev Container has it; no setting removes it
fixable=0     # a warning that devcontainer.json's settings close
agent_risk=0  # an ssh-agent with keys, or one that could not be asked
warn() { warnings+=("$1"); }
note() { notes+=("$1"); }

# 1. The Dev Containers IPC channel: REMOTE_CONTAINERS_IPC, the socket it names
#    and the helper scripts. The extension needs them to work at all; with the
#    settings on, git no longer points at them, but a process that finds them
#    can still ask the HOST for git credentials. Listed once each.
ipc=()
seen() { local x; for x in "${ipc[@]}"; do [ "$x" = "$1" ] && return 0; done; return 1; }
[ -n "${REMOTE_CONTAINERS_IPC:-}" ] && ipc+=("REMOTE_CONTAINERS_IPC=${REMOTE_CONTAINERS_IPC}")
for f in "$TMP_ROOT"/vscode-remote-containers-*.sock "$TMP_ROOT"/vscode-remote-containers-*.js; do
    [ -e "$f" ] || continue
    [ "$f" = "${REMOTE_CONTAINERS_IPC:-}" ] && continue
    seen "$f" || ipc+=("$f")
done
# Does the host answer? Ask the helper for a login, as any process here could,
# for github.com and every host this repository's remotes name (an SSH remote's
# host too: the host may keep an HTTPS login for it). Each host is asked once
# per container — the marker lives in the container's own filesystem, so a
# rebuild asks again — and all of them again with --probe. An answer is only
# tested for a password line and whether it starts with github_pat_ (a
# fine-grained token: yes = another login, pat = that token), then dropped;
# it is never printed or stored.
helper_js=""
for f in "$TMP_ROOT"/vscode-remote-containers-*.js; do
    case "$f" in */vscode-remote-containers-server-*) continue ;; esac
    [ -f "$f" ] && { helper_js="$f"; break; }
done
probe_marker="${HOME:-/nonexistent}/.local/state/devcontainer-generator/host-credential-probe"
find_node() {
    local n
    [ -n "${HOST_CREDENTIALS_CHECK_NODE:-}" ] && { printf '%s' "$HOST_CREDENTIALS_CHECK_NODE"; return; }
    for n in /vscode/vscode-server/bin/*/*/node /vscode/vscode-server/bin/*/node "${HOME:-/nonexistent}"/.vscode-server/bin/*/node; do
        [ -x "$n" ] && { printf '%s' "$n"; return; }
    done
    command -v node 2>/dev/null
}
# remote_hosts — github.com, then the host of each remote URL, once each.
remote_hosts() {
    local url h
    {
        echo github.com
        git remote -v 2>/dev/null | while read -r _ url _; do
            case "$url" in
                ssh://*) h="${url#*://}"; h="${h#*@}"; h="${h%%/*}"; h="${h%%:*}" ;;  # an SSH port is not the HTTPS one
                *://*)   h="${url#*://}"; h="${h#*@}"; h="${h%%/*}" ;;
                *@*:*)   h="${url#*@}"; h="${h%%:*}" ;;
                *) continue ;;
            esac
            case "$h" in ssh.dev.azure.com) h=dev.azure.com ;; esac
            printf '%s\n' "$h" | tr 'A-Z' 'a-z'
        done
    } | awk 'NF && !seen[$0]++'
}
# marker_answer <host> — "DATE yes|pat|no" from the marker's last line for it
marker_answer() { [ -f "$probe_marker" ] && awk -v h="$1" '$2 == h { a = $1 " " $3 } END { if (a) print a }' "$probe_marker"; }

answered=()   # "host yes|no date", one per host asked now or before
if [ -n "$helper_js" ]; then
    node_bin=""
    [ -n "${REMOTE_CONTAINERS_IPC:-}" ] && node_bin="$(find_node)"
    while IFS= read -r h; do
        prev="$(marker_answer "$h")"
        if [ -n "$node_bin" ] && { [ "$probe_now" = 1 ] || [ -z "$prev" ]; }; then
            answer=$(printf 'protocol=https\nhost=%s\n\n' "$h" | if command -v timeout >/dev/null 2>&1; then
                timeout 20 "$node_bin" "$helper_js" git-credential-helper get 2>/dev/null
            else "$node_bin" "$helper_js" git-credential-helper get 2>/dev/null; fi)
            if grep -q '^password=github_pat_.' <<<"$answer"; then a=pat
            elif grep -q '^password=.' <<<"$answer"; then a=yes; else a=no; fi
            answer=""; unset answer
            when="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
            mkdir -p "${probe_marker%/*}" 2>/dev/null && printf '%s %s %s\n' "$when" "$h" "$a" >> "$probe_marker" 2>/dev/null
            answered+=("$h $a $when")
        elif [ -n "$prev" ]; then
            answered+=("$h ${prev#* } ${prev%% *}")
        fi
    done < <(remote_hosts)
fi
# HOST_CREDENTIALS_UNLINK=on: the probe is done; delete the IPC socket and the
# client helper (never the -server- script, which the extension runs), then
# keep in the note only what is still there.
if [ "$unlink_on" = 1 ]; then
    for f in "$TMP_ROOT"/vscode-remote-containers-*.sock "$TMP_ROOT"/vscode-remote-containers-*.js; do
        case "$f" in */vscode-remote-containers-server-*) continue ;; esac
        [ -e "$f" ] && drop "$f"
    done
    left=()
    for x in "${ipc[@]}"; do [ -e "${x#REMOTE_CONTAINERS_IPC=}" ] && left+=("$x"); done
    ipc=("${left[@]}")
fi
leaked=(); tokened=()
for x in "${answered[@]}"; do
    set -- $x
    [ "$2" = yes ] && leaked+=("$1")
    [ "$2" = pat ] && tokened+=("$1")
done

asked=""     # the probe's answers; in the IPC note, or the removed note when nothing is left
if [ "${#answered[@]}" -gt 0 ]; then
    asked="
      Asked the HOST for a saved login$([ "${#leaked[@]}" -gt 0 ] && echo ' (see INFO below)'):"
    for x in "${answered[@]}"; do
        set -- $x
        asked="$asked
$(printf '        %-22s %-13s %s' "$1" "$(case "$2" in yes) echo 'returned one' ;; pat) echo 'fine-grained' ;; *) echo 'none' ;; esac)" "$3")"
    done
    [ "${#tokened[@]}" -gt 0 ] && asked="$asked
      fine-grained: a GitHub token, the kind fetch-marketplaces.sh needs on
      the host. Expected, if it is read-only (Contents: Read-only) and
      limited to the repositories it must read, like the plugin marketplace."
fi
if [ "${#ipc[@]}" -gt 0 ]; then
    note "The Dev Containers IPC socket and credential helper:
$(printf '        %s\n' "${ipc[@]}")
      VS Code needs them. Even with no git config pointing at them, a process
      here can ask the HOST for git credentials through them.$asked"
    asked=""
fi

# The guide when the host hands out a saved login. Printed after either box.
host_info() {
    [ "${#leaked[@]}" -gt 0 ] || return 0
    local h
    # $1 = rule: open with a ruler (after the short note; the warning box ends with one)
    [ "${1:-}" = rule ] && printf '============================================================================\n\n'
    cat <<'INFO'
  INFO: YOUR COMPUTER GIVES ITS SAVED LOGINS TO THIS CONTAINER

  Asked through VS Code, your computer (the host) handed over a saved
  password or token for:
INFO
    printf '\n'
    for h in "${leaked[@]}"; do printf '    - %s\n' "$h"; done
    cat <<'INFO'

  None is shown here. Any program in this container can ask the same way
  while VS Code is connected — for every login your computer has saved,
  not only the hosts this check asked about.

  Fix it on your computer, in a terminal OUTSIDE VS Code:

    1. Delete each saved login (this works for the macOS Keychain, Git
       Credential Manager and git's store helper alike):
INFO
    for h in "${leaked[@]}"; do
        printf "         printf 'protocol=https\\\\nhost=%s\\\\n\\\\n' | git credential reject\n" "$h"
    done
    case " ${leaked[*]} " in *" github.com "*) cat <<'INFO'
       github.com: then store a read-only token in its place — the
       plugin marketplace fetch needs one (fine-grained, Contents:
       Read-only, plugin-marketplace only). fetch-marketplaces.sh
       prints the steps when it cannot read the repository.
INFO
    esac
    cat <<'INFO'

    2. Still handed over after step 4? Find the helper and delete it there:
         git config --get-all credential.helper
       osxkeychain   security delete-internet-password -s <host>
                     (run it until it cannot find the item), or Keychain
                     Access: search the host, delete each "Internet password"
       !gh auth ...  gh auth logout   (github.com only)

    3. Stop git saving them again: the next HTTPS push on your computer
       would put each one straight back. Use SSH there instead — GitHub,
       GitLab and Azure DevOps all take SSH keys — with a key that asks
       before each use (1Password or Secretive), or a key with a passphrase
       kept out of the agent (AddKeysToAgent no). A token saved on your
       computer is handed over the same way: keep it to the read-only one.

    4. Check, back in this container:
         bash .devcontainer/scripts/check-host-credentials.sh --probe
       Each host should say "none" (github.com may say "fine-grained").
       If a sign-in window opens on your computer, decline it.

  Git from this container: login-github-pat for GitHub (a fine-grained
  token for this repository only); for another host, a token of the same
  narrow kind, stored the same way.

============================================================================

INFO
}

# 2. ssh-agent sockets: VS Code forwards the host agent whenever one runs on the
#    host (no setting turns that off), and an agent may run in the container.
#    Ask each for its key list — public fingerprints only.
agent_keys() {  # prints the key lines; returns 0 keys, 1 empty, 2 cannot tell
    local out rc
    command -v "$SSH_ADD" >/dev/null 2>&1 || return 2
    if command -v timeout >/dev/null 2>&1; then
        out=$(SSH_AUTH_SOCK="$1" timeout 5 "$SSH_ADD" -l 2>/dev/null); rc=$?
    else
        out=$(SSH_AUTH_SOCK="$1" "$SSH_ADD" -l 2>/dev/null); rc=$?
    fi
    [ "$rc" = 0 ] && [ -n "$out" ] && { printf '%s\n' "$out"; return 0; }
    [ "$rc" = 1 ] && grep -q 'no identities' <<<"$out" && return 1
    return 2
}
for f in "$TMP_ROOT"/vscode-ssh-auth-* "$TMP_ROOT"/ssh-*/agent.*; do
    [ -e "$f" ] || continue
    case "$f" in */vscode-ssh-auth-*) what="The HOST's ssh-agent, forwarded by VS Code" ;; *) what="An ssh-agent socket" ;; esac
    keys=$(agent_keys "$f"); rc=$?
    # HOST_CREDENTIALS_UNLINK=on: the forwarded host agent's socket goes (an
    # agent started in the container, ssh-*/agent.*, is the user's own). An
    # empty one then needs no note; one with keys keeps its warning, since the
    # listener is still reachable through the VS Code process.
    gone=0
    case "$f" in */vscode-ssh-auth-*) drop "$f" && gone=1 ;; esac
    case $rc in
        0) agent_risk=1
           warn "$f
      $what. It holds these keys, and each
      signs for any process here — git push over SSH included:
$(printf '%s\n' "$keys" | sed 's/^/        /')" ;;
        1) [ "$gone" = 1 ] || note "$f
      $what. It holds no keys now, so it
      signs nothing; a key added on the host later is usable here at once." ;;
        *) agent_risk=1
           warn "$f
      $what. ssh-add could not ask it which
      keys it holds; every key loaded in it signs for any process here." ;;
    esac
done

# 3. The VS Code Git extension's IPC socket. VS Code creates it, and sets
#    VSCODE_GIT_IPC_HANDLE in its terminals, with git.terminalAuthentication off
#    too; git only uses it when GIT_ASKPASS points at VS Code (5 below).
gitipc=()
[ -n "${VSCODE_GIT_IPC_HANDLE:-}" ] && gitipc+=("VSCODE_GIT_IPC_HANDLE=${VSCODE_GIT_IPC_HANDLE}")
for f in "$TMP_ROOT"/vscode-git-*.sock; do
    [ -e "$f" ] || continue
    [ "$f" = "${VSCODE_GIT_IPC_HANDLE:-}" ] && continue
    gitipc+=("$f")
done
if [ "${#gitipc[@]}" -gt 0 ]; then
    note "The VS Code Git extension's socket:
$(printf '        %s\n' "${gitipc[@]}")
      git does not use it while GIT_ASKPASS is unset. A request through it
      opens a sign-in prompt in your VS Code window — do not accept one you
      did not start."
fi

# 4. SSH_AUTH_SOCK pointing at a live socket (devcontainer.json blanks it).
if [ -n "${SSH_AUTH_SOCK:-}" ] && [ -S "${SSH_AUTH_SOCK}" ]; then
    fixable=1
    warn "SSH_AUTH_SOCK=${SSH_AUTH_SOCK}
      ssh and git find an ssh-agent through this variable."
fi

# 5. VS Code Git terminal authentication: GIT_ASKPASS points at VS Code.
case "${GIT_ASKPASS:-}" in
    *vscode-server*|*/extensions/git/*|*askpass*.sh)
        fixable=1
        warn "GIT_ASKPASS=${GIT_ASKPASS}
      VS Code's Git terminal authentication is on: git asks VS Code (and through
      it the HOST's GitHub sign-in) for a password." ;;
esac

# 6. A credential helper in git config that points at VS Code.
#    Several values under one key (global and system config) are named once.
if command -v git >/dev/null 2>&1; then
    helper_keys=" "
    while IFS= read -r line; do
        [ -n "$line" ] || continue
        case "$line" in
            *remote-containers*|*vscode-server*|*/tmp/vscode-*)
                case "$helper_keys" in *" ${line%% *} "*) continue ;; esac
                helper_keys="$helper_keys${line%% *} "
                fixable=1
                warn "git config ${line%% *}
      A git credential helper that asks VS Code — and through it the HOST — for
      credentials." ;;
        esac
    done < <(git config --get-regexp '^credential\..*helper$' 2>/dev/null)
fi

# 7. A Docker credential helper that asks the host for registry logins.
docker_cfg="${DOCKER_CONFIG:-${HOME:-/nonexistent}/.docker}/config.json"
if [ -f "$docker_cfg" ] && grep -q 'dev-containers-' "$docker_cfg" 2>/dev/null; then
    fixable=1
    warn "$docker_cfg
      Names a dev-containers-* credential helper: Docker asks the HOST for its
      registry logins (Docker Hub, ECR, GHCR …)."
fi

removed_note() {
    [ "${#removed[@]}" -gt 0 ] || return 0
    printf '  Deleted (HOST_CREDENTIALS_UNLINK=on), so nothing here finds them by name:\n'
    printf '        %s\n' "${removed[@]}"
    cat <<'NOTE'
      Defence in depth, not a boundary: a reconnect or window reload makes
      new ones until the next attach deletes them, and a process running as
      you can still reach a listener through the VS Code process (ptrace).
NOTE
    [ -n "$asked" ] && printf '%s\n' "${asked#$'\n'}"
    printf '\n'
}

[ "${#warnings[@]}" -eq 0 ] && [ "${#notes[@]}" -eq 0 ] && [ "${#removed[@]}" -eq 0 ] && exit 0
if [ "${#warnings[@]}" -eq 0 ] && [ "${#notes[@]}" -eq 0 ]; then
    printf '\n  Host credentials: the VS Code settings are in place.\n\n'
    removed_note
    printf '  GitHub access for this repository: login-github-pat (a fine-grained token).\n\n'
    host_info rule
    exit 0
fi

# Only notes: the settings are in place. Say what remains, briefly.
if [ "${#warnings[@]}" -eq 0 ]; then
    printf '\n  Host credentials: the VS Code settings are in place. Still here, as in every\n'
    printf '  VS Code Dev Container (no setting removes these):\n\n'
    for n in "${notes[@]}"; do printf '  - %s\n\n' "$n"; done
    removed_note
    printf '  GitHub access for this repository: login-github-pat (a fine-grained token).\n\n'
    host_info rule
    exit 0
fi

cat <<'HEAD'

============================================================================

  WARNING: THIS CONTAINER CAN REACH YOUR HOST'S CREDENTIALS

  Anything running here — Claude Code, or a compromised npm/PyPI package —
  can use these to act as you on GitHub (every repository you can reach)
  or other services. The egress firewall allows github.com.

  Found:

HEAD
for f in "${warnings[@]}"; do
    printf '  - %s\n\n' "$f"
done
if [ "${#notes[@]}" -gt 0 ]; then
    printf '  Also here, as in every VS Code Dev Container (no setting removes these):\n\n'
    for n in "${notes[@]}"; do printf '  - %s\n\n' "$n"; done
fi
removed_note
printf '  What to do:\n'
step=0
if [ "$fixable" = 1 ]; then
    step=$((step+1)); cat <<STEP
    $step. Make sure .devcontainer/devcontainer.json has the host-credential
       settings (customizations.vscode.settings: dev.containers.copyGitConfig,
       dev.containers.gitCredentialHelperConfigLocation,
       dev.containers.dockerCredentialHelper, git.terminalAuthentication,
       github.gitAuthentication; remoteEnv: SSH_AUTH_SOCK). An older config
       lacks them: run /devcontainer-generator:upgrade on the host. Then
       Rebuild Container.
STEP
fi
if [ "$agent_risk" = 1 ]; then
    step=$((step+1)); cat <<STEP
    $step. The ssh-agent forward has no setting. On the host, remove your
       GitHub key from the agent while this container is open
       (ssh-add -d <key>; on macOS, AddKeysToAgent or UseKeychain in
       ~/.ssh/config add it back on the next ssh). Or quit VS Code and start
       it with no agent: SSH_AUTH_SOCK= code .
STEP
fi
step=$((step+1)); cat <<STEP
    $step. Give the container its own GitHub access instead: a fine-grained
       token limited to this one repository —
       login-github-pat   (.devcontainer/scripts/login-github-pat.sh)
       (README.md → "Host credentials and GitHub access").

  Run again: bash .devcontainer/scripts/check-host-credentials.sh
  Fail the attach instead of warning: HOST_CREDENTIALS_CHECK=strict
  (devcontainer.json → remoteEnv).

============================================================================

STEP
host_info

[ "$mode" = strict ] && exit 1
exit 0
