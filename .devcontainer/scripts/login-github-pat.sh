#!/usr/bin/env bash
# =============================================================================
# Give this container its own GitHub access — a fine-grained token for one repo
# =============================================================================
# The container holds none of your host's credentials (devcontainer.json turns
# off VS Code's forwarding of them). When Claude must push or open pull
# requests, give the container its OWN token, limited to this one repository.
# This script is the guided version of the manual steps in README.md →
# "Host credentials and GitHub access", and it does exactly what they do:
#
#   1. read -rs GITHUB_PAT          read the token without showing it
#   2. git config --global credential.https://github.com.helper "store --file=..."
#                                   git keeps github.com credentials in
#                                   ~/.github-token/git-credentials, on a volume
#   3. git credential approve       hand the token to that helper
#   4. gh auth login --with-token   only when the image has gh (INSTALL_GH): gh does
#                                   not read ~/.git-credentials, so it needs the token too
#   5. unset GITHUB_PAT             forget it in this shell
#
# Then it asks GitHub (git ls-remote) whether the token can read the repo. That
# proves read access only: a missing write permission shows on the first push.
#
# Run it INSIDE the container (VS Code: Terminal → New Terminal, with
# "Dev Container" in the bottom-left corner). post-create.sh puts it on PATH:
#   login-github-pat            store a token
#   login-github-pat --logout   remove it again
# (or, in a container built before that: bash .devcontainer/scripts/login-github-pat.sh)
#
# Make the token first, in your browser: https://github.com/settings/personal-access-tokens/new
# (Settings → Developer settings → Fine-grained tokens → Generate new token).
# Resource owner: whoever owns the repository. Repository access: Only select
# repositories → this one. Permissions: Contents, Pull requests and Issues, read and
# write. Set an expiry. Keep the page open — GitHub shows the token once. The script
# prints the link and these settings before it asks for the token, unless origin is
# on another host.
#
# Every process in the container can read that folder, so the token's scope is the
# protection: one repository, three permissions, an expiry. The folder is a volume,
# so the token survives Rebuild Container and post-create.sh points git back at it.
# Removing it takes --logout; revoke it on GitHub too when you are done. A config
# from before the volume has no such folder: the token then goes in ~/.git-credentials
# and is gone after Rebuild Container.
#
# Test seams: LOGIN_GITHUB_PAT_ALLOW_HOST=1 skips the in-container check,
# LOGIN_GITHUB_PAT_NO_VERIFY=1 skips the git ls-remote call, LOGIN_GITHUB_PAT_GH
# names the gh binary to use, LOGIN_GITHUB_PAT_DIR the token folder.
# =============================================================================
set -uo pipefail

say()  { printf '%s\n' "$*"; }
fail() { printf 'login-github-pat: %s\n' "$*" >&2; exit 1; }

case "${1:-}" in
    ""|--logout) ;;
    -h|--help) awk 'NR == 1 { next } /^# =====/ { n++; next } n == 3 { exit } { sub(/^# ?/, ""); print }' "$0"; exit 0 ;;
    *) fail "unknown option '$1' (use --logout or --help)" ;;
esac

# Inside the container only: on the host the token would reach every process
# on your machine, and the host already has its own GitHub login.
if [ "${LOGIN_GITHUB_PAT_ALLOW_HOST:-}" != 1 ] && [ ! -f /.dockerenv ] && [ -z "${REMOTE_CONTAINERS:-}" ]; then
    fail "this looks like your own machine, not the dev container. Open a terminal in VS Code with \"Dev Container\" in the bottom-left corner and run it there."
fi

command -v git >/dev/null 2>&1 || fail "git is not installed in this container"
gh_bin="${LOGIN_GITHUB_PAT_GH:-gh}"

token_dir="${LOGIN_GITHUB_PAT_DIR:-$HOME/.github-token}"
if [ -d "$token_dir" ] && [ -w "$token_dir" ]; then
    chmod 700 "$token_dir"
    helper="store --file=$token_dir/git-credentials"
    where="$token_dir (a volume: it survives Rebuild Container)"
    export GH_CONFIG_DIR="$token_dir/gh"
else
    helper="store"
    where="~/.git-credentials (this container only: it is gone after Rebuild Container)"
fi

if [ "${1:-}" = --logout ]; then
    git config --global credential.https://github.com.helper "$helper"
    printf 'protocol=https\nhost=github.com\n\n' | git credential reject
    if command -v "$gh_bin" >/dev/null 2>&1; then
        env -u GH_TOKEN -u GITHUB_TOKEN "$gh_bin" auth logout --hostname github.com >/dev/null 2>&1 || true
    fi
    say "Removed the stored github.com token from this container."
    say "Revoke it on GitHub too: Settings → Developer settings → Fine-grained tokens."
    exit 0
fi

# origin as owner/repo when it is on github.com, else empty. Never print origin_url:
# an https URL can carry a password.
origin_url="$(git remote get-url origin 2>/dev/null || true)"
github_repo=""
case "$origin_url" in
    https://github.com/*|https://*@github.com/*|ssh://git@github.com/*) github_repo="${origin_url#*github.com/}" ;;
    git@github.com:*) github_repo="${origin_url#git@github.com:}" ;;
esac
github_repo="${github_repo%/}"
github_repo="${github_repo%.git}"

# Where to make the token. No origin yet still means GitHub: that is what this
# command is for. An origin on another host does not, so it gets no GitHub link.
if [ -n "$origin_url" ] && [ -z "$github_repo" ]; then
    say "Note: origin is not on github.com, and this stores a token for github.com only."
else
    say "Make the token in the browser on your own machine, if you have not yet:"
    say "  https://github.com/settings/personal-access-tokens/new"
    if [ -n "$github_repo" ]; then
        say "  Resource owner:    ${github_repo%%/*} (a token for another owner cannot reach this repository)"
        say "  Repository access: Only select repositories → $github_repo"
    else
        say "  Resource owner:    the repository's owner (a token for another owner cannot reach it)"
        say "  Repository access: Only select repositories → this repository"
    fi
    say "  Permissions:       Contents, Pull requests and Issues, each read and write"
    say "  Expiration:        30 days"
    say "GitHub shows the token once, so keep the page open. Your organisation may have to approve it."
fi
say ""
say "Paste the fine-grained token from GitHub, then press Enter."
say "Nothing is shown while you paste — that is on purpose."
printf 'Token: '
IFS= read -rs GITHUB_PAT || true
say ""
GITHUB_PAT="${GITHUB_PAT//[[:space:]]/}"

[ -n "$GITHUB_PAT" ] || fail "no token read — nothing stored"
case "$GITHUB_PAT" in
    github_pat_*) ;;
    ghp_*|gho_*|ghu_*)
        unset GITHUB_PAT
        fail "that is a classic or OAuth token: it reaches every repository your account can. Make a fine-grained token (it starts with github_pat_) limited to this repository." ;;
    *) say "Warning: a fine-grained token starts with github_pat_ — storing it anyway." ;;
esac

git config --global credential.https://github.com.helper "$helper"
printf 'protocol=https\nhost=github.com\nusername=x-access-token\npassword=%s\n\n' "$GITHUB_PAT" | git credential approve
say "Stored for github.com in $where."

# gh keeps its own login. The token reaches it on stdin, never on a command line,
# and a GH_TOKEN in this shell is cleared for the call because gh refuses to store
# a login while one is set. --insecure-storage names the file gh uses when it has no
# keyring: a keyring, were one ever present, would not be on the volume.
status=0
if command -v "$gh_bin" >/dev/null 2>&1; then
    if gh_err=$(printf '%s\n' "$GITHUB_PAT" | env -u GH_TOKEN -u GITHUB_TOKEN "$gh_bin" auth login --hostname github.com --git-protocol https --insecure-storage --with-token 2>&1 >/dev/null); then
        say "gh is logged in with the same token."
        if [ -n "${GH_TOKEN:-}${GITHUB_TOKEN:-}" ]; then
            say "Note: GH_TOKEN or GITHUB_TOKEN is set in this shell, and gh uses that instead of this login."
        fi
    else
        say "Warning: gh could not log in with this token, so git is set up but gh is not."
        [ -n "$gh_err" ] && say "$gh_err"
        status=1
    fi
fi
unset GITHUB_PAT

if [ "${LOGIN_GITHUB_PAT_NO_VERIFY:-}" = 1 ]; then
    exit "$status"
fi
if [ -z "$github_repo" ]; then
    say "No github.com origin to check against — the token is stored for github.com."
    exit "$status"
fi
case "$origin_url" in
    https://*)
        if GIT_TERMINAL_PROMPT=0 git ls-remote --heads origin >/dev/null 2>&1; then
            say "Checked: the token can read https://github.com/$github_repo."
        else
            say "Warning: GitHub refused the token for https://github.com/$github_repo."
            say "Check that its resource owner is ${github_repo%%/*}, that it is limited to this repository, that your organisation has approved it, and that it has not expired."
            exit 1
        fi ;;
    *)
        say "Note: origin uses SSH. The token works over HTTPS only:"
        say "  git remote set-url origin https://github.com/$github_repo.git" ;;
esac
exit "$status"
