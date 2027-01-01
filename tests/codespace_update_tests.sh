#!/usr/bin/env bash
# Runs the app's update script against throwaway repositories. No network, no Codespace.
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SCRIPT="$ROOT_DIR/g2ray_app/app/src/main/assets/codespace-update.sh"
TMP=$(mktemp -d)
trap 'rm -rf -- "$TMP"' EXIT
export GIT_CONFIG_GLOBAL="$TMP/gitconfig" GIT_CONFIG_NOSYSTEM=1
git config --global user.name Test
git config --global user.email test@example.com
git config --global init.defaultBranch main
git config --global core.autocrlf false
git config --global uploadpack.allowAnySHA1InWant true
fail() { printf 'FAIL: %s\n--- output\n%s\n' "$1" "${out:-}" >&2; exit 1; }

# Nobody is connected, whatever the machine that runs these tests is doing.
mkdir -p "$TMP/quiet"
printf '#!/bin/sh\n' > "$TMP/quiet/ss"
chmod +x "$TMP/quiet/ss"
export PATH="$TMP/quiet:$PATH"

# A tiny project whose image state and engine are read from files.
seed="$TMP/seed"
git init --quiet "$seed"
mkdir -p "$seed/.devcontainer"
cat > "$seed/g2ray.sh" <<'S'
[[ "${G2RAY_SOURCE_ONLY:-}" == 1 ]] || exit 9
runtime_tuning_diagnostics() { printf 'Xray binary: installed=1 image_pin=1 state=%s\n' "$(cat data/image)"; }
xray_running() { [[ -e data/engine ]]; }
S
printf '/data/\n/logs/\n' > "$seed/.gitignore"
echo one > "$seed/.devcontainer/Dockerfile"
echo old > "$seed/server.txt"
git -C "$seed" add . && git -C "$seed" commit --quiet -m old
old=$(git -C "$seed" rev-parse HEAD)
echo new > "$seed/server.txt" && git -C "$seed" commit --quiet -am new
new=$(git -C "$seed" rev-parse HEAD)
echo two > "$seed/.devcontainer/Dockerfile" && git -C "$seed" commit --quiet -am image
image=$(git -C "$seed" rev-parse HEAD)
mkdir -p "$seed/g2ray_app" "$seed/tests"
echo app > "$seed/g2ray_app/App.kt"; echo text > "$seed/README.md"; echo test > "$seed/tests/a.sh"
echo owner/project > "$seed/mobile-release-repo.txt"
git -C "$seed" add . && git -C "$seed" commit --quiet -m app
app=$(git -C "$seed" rev-parse HEAD)

make_space() { # name, commit of the account's repository and Codespace
    git init --quiet --bare "$TMP/$1.git"
    git -C "$seed" push --quiet "$TMP/$1.git" "$2:refs/heads/main"
    git clone --quiet "$TMP/$1.git" "$TMP/$1"
    mkdir -p "$TMP/$1/data"
    echo matches > "$TMP/$1/data/image"
    echo secret > "$TMP/$1/data/config.json"
}
boot=1
run() { # name, target, mode
    code=0
    out=$({ printf 'SOURCE=owner/project TARGET=%s MODE=%s\n' "$2" "${3:-update}"; cat "$SCRIPT"; } |
        G2RAY_UPDATE_ROOT="$TMP/$1" G2RAY_UPDATE_URL="$seed" G2RAY_UPDATE_STARTED="boot-$boot" G2RAY_UPDATE_LOOK_SEC=0 bash -s 2>&1) || code=$?
}
head_of() { git -C "$1" rev-parse "${2:-HEAD}"; }

make_space plain "$old"
run plain "$new"
[[ $code == 10 && "$out" == *repository=updated* && "$(head_of "$TMP/plain")" == "$new" &&
    "$(head_of "$TMP/plain.git" main)" == "$new" ]] || fail "a plain update must move checkout and repository"
[[ "$(cat "$TMP/plain/data/config.json")" == secret && -z "$(git -C "$TMP/plain" status --porcelain)" ]] ||
    fail "server data must stay"
run plain "$new"
[[ $code == 10 && "$out" == *repository=current* ]] || fail "the restart is still due if the first answer was lost"
boot=2
run plain "$new"
[[ $code == 0 && "$out" == *repository=current* && "$out" != *backup=* ]] || fail "after the restart nothing is left to do"
printf 'PASS: a plain update moves checkout and repository, keeps the data and is repeatable\n'

run plain "$image"
[[ $code == 42 && "$(head_of "$TMP/plain")" == "$image" ]] || fail "a changed image must ask for a rebuild"
run plain "$image"
[[ $code == 42 ]] || fail "the rebuild is still due if the first answer was lost"
boot=3
run plain "$image"
[[ $code == 0 ]] || fail "after the rebuild nothing is left to do"
printf 'PASS: a changed container definition asks for a rebuild\n'

run plain "$app"
[[ $code == 0 && "$(head_of "$TMP/plain")" == "$app" && "$(head_of "$TMP/plain.git" main)" == "$app" ]] ||
    fail "new app files must not restart the server"
make_space due "$old"
run due "$new"
run due "$app"
[[ $code == 42 ]] || fail "a changed image between two versions must ask for a rebuild"
make_space due2 "$image"
echo change > "$seed/server.txt" && git -C "$seed" commit --quiet -am server
server=$(git -C "$seed" rev-parse HEAD)
echo more > "$seed/README.md" && git -C "$seed" commit --quiet -am text
text=$(git -C "$seed" rev-parse HEAD)
run due2 "$server"
[[ $code == 10 ]] || fail "changed server files need a restart"
run due2 "$text"
[[ $code == 10 ]] || fail "a restart that is still due must not be forgotten"
printf 'PASS: only changed server files restart the server\n'

make_space drift "$new"
echo outdated_build > "$TMP/drift/data/image"
run drift "$new"
[[ $code == 42 ]] || fail "an old image under a current checkout must ask for a rebuild"
rm "$TMP/drift/data/image"
run drift "$new"
[[ $code == 42 && "$out" == *image=unknown* ]] || fail "an unreadable image state must ask for a rebuild"
printf 'PASS: an outdated image is found although the checkout is current\n'

make_space own "$old"
echo mine > "$TMP/own/mine.txt"
git -C "$TMP/own" add mine.txt && git -C "$TMP/own" commit --quiet -m mine
mine=$(head_of "$TMP/own")
git -C "$TMP/own" push --quiet origin main
echo draft > "$TMP/own/draft.txt"; echo edited > "$TMP/own/server.txt"
run own "$new"
backup=$(sed -n 's/^backup=//p' <<< "$out")
[[ $code == 10 && -n "$backup" && "$(head_of "$TMP/own")" == "$new" && "$(head_of "$TMP/own" "$backup")" == "$mine" ]] ||
    fail "own commits must be kept on a branch"
[[ "$(head_of "$TMP/own.git" main)" == "$new" && "$(head_of "$TMP/own.git" "$backup")" == "$mine" ]] ||
    fail "the repository's own commits must be kept on a branch as well"
[[ "$(git -C "$TMP/own" show 'stash@{0}:server.txt')" == edited &&
    "$(git -C "$TMP/own" show 'stash@{0}^3:draft.txt')" == draft ]] || fail "edited and new files must be in the stash"
printf 'PASS: own commits and changed files are saved before they are replaced\n'

make_space readonly "$old"
printf '#!/bin/sh\necho "denied ghs_abcdefghijklmnop" >&2\nexit 1\n' > "$TMP/readonly.git/hooks/pre-receive"
chmod +x "$TMP/readonly.git/hooks/pre-receive"
run readonly "$new"
[[ $code == 10 && "$out" == *'repository=failed'* && "$out" != *ghs_abc* && "$(head_of "$TMP/readonly")" == "$new" ]] ||
    fail "a refused push must not stop the server update or print a token"
refuse() { # name, owner of the repository, account of the Codespace
    printf '#!/bin/sh\necho "Permission to %s/project.git denied to %s." >&2\nexit 1\n' "$2" "$3" > "$TMP/$1.git/hooks/pre-receive"
    chmod +x "$TMP/$1.git/hooks/pre-receive"
}
make_space foreign "$old"
refuse foreign other-owner me
run foreign "$new"
[[ $code == 10 && "$out" == *'repository=foreign: other-owner'* && "$(head_of "$TMP/foreign")" == "$new" ]] ||
    fail "somebody else's repository is not a failed update"
make_space locked "$old"
refuse locked Me me
run locked "$new"
[[ $code == 10 && "$out" == *'repository=failed'* ]] || fail "the account's own repository must be tried again"
printf 'PASS: a refused repository update still updates the server\n'

make_space wrong "$old"
run wrong 1111111111111111111111111111111111111111
[[ $code == 1 && "$out" == *'not in owner/project'* && "$(head_of "$TMP/wrong")" == "$old" ]] ||
    fail "an unknown version must change nothing"
( flock 9; run wrong "$new"; [[ $code == 11 && "$(head_of "$TMP/wrong")" == "$old" ]] ) 9>"$TMP/wrong/data/app-update.lock" ||
    fail "two updates must not run at once"
printf 'PASS: an unknown version or a second update changes nothing\n'

make_space newer "$app"
run newer "$new"
[[ $code == 1 && "$out" == *'already has a newer version'* && "$(head_of "$TMP/newer")" == "$app" &&
    "$(head_of "$TMP/newer.git" main)" == "$app" ]] || fail "a newer server must not be replaced by an older one"
make_space ahead "$old"
git -C "$seed" push --quiet "$TMP/ahead.git" "$app:refs/heads/main"
run ahead "$new"
[[ $code == 10 && "$out" == *repository=newer* && "$(head_of "$TMP/ahead")" == "$new" &&
    "$(head_of "$TMP/ahead.git" main)" == "$app" ]] || fail "a newer repository must not be replaced by an older version"
printf 'PASS: nothing newer is replaced by something older\n'

# A download that hangs is cut off without any message.
make_space hangs "$old"
mkdir -p "$TMP/bin"
printf '#!/bin/sh\ncase " $* " in *" fetch "*) exit 124;; esac\nshift\nexec "$@"\n' > "$TMP/bin/timeout"
chmod +x "$TMP/bin/timeout"
PATH="$TMP/bin:$PATH" run hangs "$new"
[[ $code == 1 && "$out" == *'Download failed: no answer'* ]] || fail "a silent timeout must be called a failed download"
printf 'PASS: a download without an answer is reported as such\n'

# Somebody is connected: lasting connections with traffic, also if most of it goes one way.
# The server's own checks: fourteen that last, but are nearly empty, and some with traffic that are always new ones.
mkdir -p "$TMP/people" "$TMP/checks"
cat > "$TMP/people/ss" <<'FAKE'
#!/bin/bash
echo "0 0 [::1]:443 [::1]:50001"; printf '\t cubic bytes_sent:900000 bytes_acked:900000 bytes_received:780 segs_out:9\n'
echo "0 0 [::1]:443 [::1]:50002"; printf '\t cubic bytes_sent:505 bytes_acked:505 bytes_received:20399 segs_out:9\n'
FAKE
cat > "$TMP/checks/ss" <<'FAKE'
#!/bin/bash
for i in {1..14}; do echo "0 0 [::1]:443 [::1]:$((50000 + i))"; printf '\t cubic bytes_sent:3019 bytes_acked:3019 bytes_received:1492 segs_out:5\n'; done
for i in {1..5}; do echo "0 0 [::1]:443 [::1]:$i$RANDOM"; printf '\t cubic bytes_sent:90000 bytes_received:90000\n'; done
FAKE
chmod +x "$TMP/people/ss" "$TMP/checks/ss"
for due in restart:new:10 rebuild:image:42; do
    IFS=: read -r what version normal <<< "$due"
    make_space "busy-$what" "$old"
    PATH="$TMP/people:$PATH" run "busy-$what" "${!version}"
    [[ $code == 12 && "$out" == *pending=$what* && "$(head_of "$TMP/busy-$what")" == "${!version}" ]] ||
        fail "a $what must wait while somebody is connected"
    PATH="$TMP/checks:$PATH" run "busy-$what" "${!version}"
    [[ $code == "$normal" && "$out" != *pending=* ]] || fail "the server's own checks are nobody"
done
touch "$TMP/busy-restart/data/engine"
boot=next
PATH="$TMP/people:$PATH" run busy-restart "$new" verify
[[ $code == 0 && "$out" == *connected=yes* ]] || fail "verify must tell that somebody is connected"
PATH="$TMP/checks:$PATH" run busy-restart "$new" verify
[[ $code == 0 && "$out" != *connected=* ]] || fail "verify must not take its own checks for somebody"
boot=3
printf 'PASS: nobody who is connected gets cut off\n'

run plain "$app" verify
[[ $code == 0 && "$out" == *image=matches* && "$out" == *engine=stopped* ]] || fail "verify must report the state"
touch "$TMP/plain/data/engine"
run plain "$app" verify
[[ "$out" == *engine=running* ]] || fail "verify must see the engine"
run plain "$new" verify
[[ $code == 1 && "$(head_of "$TMP/plain")" == "$app" ]] || fail "verify must fail on another version and change nothing"
# The files are new and the engine runs, but it is still the old one.
for due in restart rebuild; do
    echo "boot-$boot $due" > "$TMP/plain/data/app-update-pending"
    run plain "$app" verify
    [[ $code == 10 && "$out" == *pending=$due* && -s "$TMP/plain/data/app-update-pending" ]] || fail "verify must name a $due that is still due"
    echo "boot-before $due" > "$TMP/plain/data/app-update-pending"
    run plain "$app" verify
    [[ $code == 0 && "$out" != *pending=* ]] || fail "a $due that happened is not due any more"
done
echo "boot-$boot nothing" > "$TMP/plain/data/app-update-pending"
run plain "$app" verify
[[ $code == 0 && "$out" != *pending=* ]] || fail "nothing is due"
printf 'PASS: verification only reads\n'
