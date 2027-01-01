# Sent by the Android app to a running Codespace and executed there by "bash -l -s".
# It must not rely on anything in the checkout, because that can be months old.
# The app puts SOURCE (owner/repository), TARGET (commit) and MODE (update or verify) in front.
# Results are "key=value" lines. Exit codes: 0 done, 10 restart needed, 42 container rebuild needed,
# 12 restart or rebuild needed, but somebody is using the server right now.
set -uo pipefail
export GIT_TERMINAL_PROMPT=0 GH_PROMPT_DISABLED=1

fail() { printf 'error=%s\n' "$1"; exit "${2:-1}"; }
short() { tr '\r\n' '  ' | sed -E 's/(gh[a-z]_|github_pat_)[A-Za-z0-9_]+/***/g' | cut -c1-200; }

[[ "${SOURCE:-}" =~ ^[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9._-]+$ && "${TARGET:-}" =~ ^[0-9a-f]{40}$ ]] ||
    fail "Invalid request."
ROOT="${G2RAY_UPDATE_ROOT:-/workspaces/$(basename "${GITHUB_REPOSITORY:-G2rayXCodeLeafy}")}"
[[ -d "$ROOT/.git" && -f "$ROOT/g2ray.sh" ]] || fail "This Codespace does not contain the G2Ray project."
cd "$ROOT" || fail "Cannot open the project."
SOURCE_URL="${G2RAY_UPDATE_URL:-https://github.com/$SOURCE.git}"

# Only this helper runs git without hooks; the user's own settings stay as they are.
g() { git -c core.hooksPath=/dev/null -c submodule.recurse=false -c advice.detachedHead=false "$@"; }

image_state() {
    # Same comparison as the server's own diagnostics: version and every patch of the installed core.
    # shellcheck disable=SC1091
    (G2RAY_SOURCE_ONLY=1; source ./g2ray.sh >/dev/null 2>&1; runtime_tuning_diagnostics 2>/dev/null) |
        sed -n 's/^Xray binary:.* state=\([a-z_]*\).*/\1/p' | head -n 1
}

engine_state() {
    # shellcheck disable=SC1091
    (G2RAY_SOURCE_ONLY=1; source ./g2ray.sh >/dev/null 2>&1; xray_running) && echo running || echo stopped
}

# The server tests its own public routes after every start and every few minutes. That leaves up to sixteen
# connections open for more than a minute, each with less than 5 KB. A server in use has dozens with over 16 KB.
# So only those count, and only if they are still there three seconds later.
peers() {
    ss -Htin state established '( sport = :443 )' 2>/dev/null | awk '
        /^[[:space:]]/ {
            bytes = 0
            for (i = 1; i <= NF; i++) if ($i ~ /^bytes_(sent|received):/) { split($i, part, ":"); bytes += part[2] }
            if (bytes > 16384) print peer
            next
        }
        { peer = $4 }' | sort
}
somebody_connected() {
    command -v ss >/dev/null 2>&1 || return 1
    local before
    before=$(peers)
    sleep "${G2RAY_UPDATE_LOOK_SEC:-3}"
    (( $(comm -12 <(printf '%s\n' "$before") <(peers) | grep -c .) >= 2 ))
}
# The new files are in place. What still has to follow would cut off everybody who is connected.
still_due() { # restart or rebuild, exit code
    if somebody_connected; then printf 'pending=%s\n' "$1"; exit 12; fi
    exit "$2"
}

# Different after every start of the container. Until then the old version keeps running, and
# this note tells so even if the connection of an earlier run was lost halfway.
started="${G2RAY_UPDATE_STARTED:-$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)/$(awk '{print $22}' /proc/1/stat 2>/dev/null)}"
PENDING=data/app-update-pending

mkdir -p data
exec 9>data/app-update.lock
flock -n 9 || fail "Another update is running in this Codespace." 11

before=$(g rev-parse --verify HEAD) || fail "The project's Git data cannot be read."
printf 'before=%s\n' "$before"
if [[ "${MODE:-update}" == verify ]]; then
    printf 'image=%s\nengine=%s\n' "$(image_state)" "$(engine_state)"
    [[ "$before" == "$TARGET" ]] || fail "The Codespace is at ${before:0:9}, not at ${TARGET:0:9}."
    # New files alone are not enough: until the restart the old server goes on.
    pending=$(cat "$PENDING" 2>/dev/null)
    if [[ "$pending" == "$started restart" || "$pending" == "$started rebuild" ]]; then
        printf 'pending=%s\n' "${pending##* }"
        exit 10
    fi
    # Whoever started this server only for the update must not stop it then.
    if somebody_connected; then printf 'connected=yes\n'; fi
    exit 0
fi

fetched=
for attempt in 1 2 3; do
    message=$(timeout 90 git -c core.hooksPath=/dev/null fetch --quiet --no-tags --no-recurse-submodules \
        "$SOURCE_URL" refs/heads/main 2>&1) && fetched=1 && break
    sleep "$attempt"
done
[[ -n "$fetched" ]] || fail "Download failed: $(short <<< "${message:-no answer from GitHub}")"
g cat-file -e "$TARGET^{commit}" 2>/dev/null && g merge-base --is-ancestor "$TARGET" FETCH_HEAD ||
    fail "The requested version is not in $SOURCE."
[[ -z "$(g ls-tree "$TARGET" data logs)" ]] || fail "The requested version would overwrite saved server data."
[[ "$before" == "$TARGET" ]] || ! g merge-base --is-ancestor "$TARGET" "$before" ||
    fail "This Codespace already has a newer version (${before:0:7}) than ${TARGET:0:7}. Nothing was changed."

stamp=$(date -u +%Y%m%d-%H%M%S)
backup="before-update-$stamp"
# Nothing of the user is lost: changed files go to a stash, own commits to a branch.
if [[ -n "$(g status --porcelain --untracked-files=normal)" ]]; then
    g -c user.name=G2Ray -c user.email=g2ray@localhost stash push --quiet --include-untracked -m "$backup" ||
        fail "Changed files could not be saved."
    printf 'stash=%s\n' "$backup"
fi
if ! g merge-base --is-ancestor "$before" "$TARGET"; then
    g branch "$backup" "$before" || fail "Own commits could not be saved."
    printf 'backup=%s\n' "$backup"
fi
if [[ "$before" != "$TARGET" ]]; then
    need=nothing
    # The server uses neither the app's source and update address nor tests and documents.
    g diff --quiet "$before" "$TARGET" -- . ':(exclude)g2ray_app' ':(exclude)tests' ':(exclude)worker' \
        ':(exclude).github' ':(exclude)mobile-release-repo.txt' ':(exclude,glob)*.md' || need=restart
    g diff --quiet "$before" "$TARGET" -- .devcontainer || need=rebuild
    due=$(cat "$PENDING" 2>/dev/null)
    if [[ "$due" == "$started rebuild" || ( "$need" == nothing && "$due" == "$started restart" ) ]]; then
        need=${due##* }
    fi
    printf '%s %s\n' "$started" "$need" > "$PENDING" || fail "The Codespace's disk is not writable."
fi
if [[ "$before" != "$TARGET" || "$(g symbolic-ref --quiet --short HEAD)" != main ]]; then
    g checkout --quiet -B main "$TARGET" || fail "The new version could not be checked out."
fi
[[ "$(g rev-parse --verify HEAD)" == "$TARGET" && -z "$(g status --porcelain --untracked-files=no)" ]] ||
    fail "The new version could not be verified."

# The Codespace's own token may write to its repository, so the app needs no such permission.
# A refused push leaves the server updated all the same.
update_repository() {
    local old
    old=$(timeout 30 git ls-remote --exit-code origin refs/heads/main 2>&1) || { printf 'failed: %s' "$(short <<< "$old")"; return; }
    old=${old%%[[:space:]]*}
    [[ "$old" != "$TARGET" ]] || { printf 'current'; return; }
    g cat-file -e "$old^{commit}" 2>/dev/null || timeout 60 git fetch --quiet --no-tags origin "$old" 2>/dev/null
    # Somebody published a newer version there in the meantime.
    ! g merge-base --is-ancestor "$TARGET" "$old" 2>/dev/null || { printf 'newer'; return; }
    local -a push=("$TARGET:refs/heads/main")
    if ! g merge-base --is-ancestor "$old" "$TARGET" 2>/dev/null; then
        push=("$old:refs/heads/$backup" "+$TARGET:refs/heads/main")
    fi
    if old=$(timeout 90 git -c core.hooksPath=/dev/null push --quiet --atomic \
        "--force-with-lease=refs/heads/main:$old" origin "${push[@]}" 2>&1); then
        printf 'updated'
    elif [[ "$old" =~ Permission\ to\ ([A-Za-z0-9-]+)/[^[:space:]]+\ denied\ to\ ([A-Za-z0-9-]+) &&
        "${BASH_REMATCH[1],,}" != "${BASH_REMATCH[2],,}" ]]; then
        # Made from somebody else's repository. Its owner updates that one.
        printf 'foreign: %s' "${BASH_REMATCH[1]}"
    else
        printf 'failed: %s' "$(short <<< "$old")"
    fi
}
printf 'repository=%s\n' "$(update_repository)"
g fetch --quiet origin main 2>/dev/null || true
g branch --quiet --set-upstream-to=origin/main main 2>/dev/null || true

image=$(image_state)
printf 'checkout=%s\nimage=%s\n' "$TARGET" "${image:-unknown}"
pending=$(cat "$PENDING" 2>/dev/null)
if [[ "$image" != matches || "$pending" == "$started rebuild" ]]; then still_due rebuild 42; fi
if [[ "$pending" == "$started restart" ]]; then still_due restart 10; fi
rm -f "$PENDING"
exit 0
