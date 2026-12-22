#!/usr/bin/env bash
# First-run smoke test (BOU-231).
#
# Walks the documented path a newcomer takes — install.sh, wagoe new,
# bb quickstart, start the app — inside a *bare* container, and asserts on the
# result rather than on exit codes. It also runs the first run the quickstart
# page documents, verbatim, in bash, zsh and fish (BOU-604).
#
# Run locally exactly as CI does:
#   scripts/first-run-smoke.sh
#
# Two properties make this test worth having, and both are easy to lose:
#
#   1. It runs in a container with nothing installed. Every install.sh defect
#      found in BOU-226 needed an environment with no Java, no unzip, no sudo —
#      conditions no maintainer's laptop and no GitHub runner reproduces. Run
#      this on the runner directly and it silently proves nothing.
#
#   2. It knows WHICH Wagoe it is testing, and says so. install.sh installs the
#      CLI from the published tag, and generated projects pin
#      com.wagoe/wagoe-tools from Clojars — so a naive run exercises shipped
#      code and passes while the branch is broken. SMOKE_TARGET picks the one
#      under test, and each mode asserts that it got what it asked for:
#
#        worktree (default) — rewrite every com.wagoe pin to :local/root, then
#          fail if any pin survived. Gates every push, in ci.yml.
#        released           — leave the pins alone, then fail if any :local/root
#          crept in. Runs the published tag exactly as a visitor gets it.
#
# Why `released` exists (BOU-402). The worktree mode is the configuration in
# which a stale release passes: 1.0.0-beta-5 shipped the pre-BOU-319 dev/user.clj
# — thirteen lines of go/reset/halt — so `bb quickstart` closed by telling users
# to run (status), and (status) did not resolve. main had the fix; the tag
# predated it, and nothing exercised the tag. The same run catches BOU-401.
#
# Both modes run the installer and the assertions from THIS checkout. Only the
# artifacts differ. Curling get.wagoe.org instead would make steps 1-2 test a CDN
# rather than scripts/install.sh, and stop reporting installer defects.
#
# Asserting on exit codes is not enough: `bb quickstart` reported 8/8 Done and
# exit 0 while the app was not running (BOU-226) and while the sample module's
# table did not exist (BOU-256). Only the HTTP and migration assertions caught
# those.
set -euo pipefail

IMAGE="${SMOKE_IMAGE:-ubuntu:24.04}"
TARGET="${SMOKE_TARGET:-worktree}"
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
. "$REPO_ROOT/scripts/lib/quickstart-failed-steps.sh"
. "$REPO_ROOT/scripts/lib/log-excerpt.sh"

case "$TARGET" in
  worktree|released) ;;
  *) echo "SMOKE_TARGET must be worktree or released, got: $TARGET" >&2; exit 2 ;;
esac

# The archlinux image publishes amd64 only, so covering Arch from an Apple
# Silicon machine needs emulation. Opt-in rather than automatic: an emulated run
# is several times slower and would silently distort the timing this test
# reports.
PLATFORM_ARG=()
[ -n "${SMOKE_PLATFORM:-}" ] && PLATFORM_ARG=(--platform "$SMOKE_PLATFORM")
# SMOKE_DNS="1.1.1.1 8.8.8.8": name servers for the container. On GitHub
# runners the upstream Docker hands containers stopped answering (BOU-975).
for ns in ${SMOKE_DNS:-}; do PLATFORM_ARG+=(--dns "$ns"); done

echo "── First-run smoke test"
echo "   image:  $IMAGE${SMOKE_PLATFORM:+  (platform: $SMOKE_PLATFORM)}"
echo "   repo:   $REPO_ROOT"
echo "   target: $TARGET${SMOKE_AI:+   ai: $SMOKE_AI}"
echo "   dns:    host $(grep -h ^nameserver /etc/resolv.conf 2>/dev/null | awk '{print $2}' | xargs)${SMOKE_DNS:+, container $SMOKE_DNS}"
echo

docker run --rm \
  ${PLATFORM_ARG[@]+"${PLATFORM_ARG[@]}"} \
  -v "$REPO_ROOT:/repo:ro" \
  -e REPO=/repo \
  -e "TARGET=$TARGET" \
  -e "SMOKE_AI=${SMOKE_AI:-}" \
  -e "GITHUB_TOKEN=${GITHUB_TOKEN:-}" \
  -e "APT_MIRROR=${SMOKE_APT_MIRROR:-}" \
  "$IMAGE" bash -euo pipefail -c "$(declare -f quickstart_failed_steps log_excerpt)"'
# On failure, show the log the failing step just wrote. Steps send
# their output to /tmp/*.log, so the failure line alone said what broke but
# never why: "Failed to create admin user." and "quickstart scaffolded no
# migration at all" both arrived with no cause (BOU-525).
fail() {
  echo
  # `|| true`: before the first step writes a log, ls finds nothing and,
  # under -euo pipefail, would end the shell before the message below.
  last_log="$(ls -t /tmp/*.log 2>/dev/null | head -1 || true)"
  if [ -n "$last_log" ] && [ "$last_log" != "${LOG_EXCERPT_SHOWN:-}" ]; then
    log_excerpt "$last_log"
  fi
  echo "SMOKE FAILURE: $*"
  exit 1
}
ok()   { echo "  ok — $*"; }

echo "   in container: $(grep ^nameserver /etc/resolv.conf | xargs)"

# ── 0. package manager ──────────────────────────────────────────────────────
# SMOKE_IMAGE has always been a parameter, but the body hardcoded apt-get, so
# pointing it at Fedora failed on packaging rather than on a defect — the matrix
# cell would look broken without telling you anything. Detect instead, and pin
# the *expected* prerequisite hint to the same detection, because that hint is
# what step 1 asserts on.
export DEBIAN_FRONTEND=noninteractive
if command -v apt-get >/dev/null 2>&1; then
  PKG=apt; EXPECT_HINT="apt-get install"
  # archive.ubuntu.com took up to four minutes from a GitHub runner; CI points
  # the container at the mirror the runner itself uses, and falls back to the
  # archive when that mirror is down. Error-Mode=any: a failed fetch otherwise
  # exits 0 and surfaces later as "Unable to locate package curl".
  # A 20 s timeout per fetch: a host that accepts and then stalls held one
  # attempt for minutes (BOU-1045).
  APT_OPTS="-o Acquire::http::Timeout=20"
  apt_update() { apt-get update -qq $APT_OPTS -o APT::Update::Error-Mode=any >/tmp/pkg.log 2>&1; }
  # Three tries with a pause: the mirrors drop connections for minutes at a
  # time, and one failed fetch failed the whole merge queue (BOU-1045).
  apt_update_retried() {
    local try
    for try in 1 2 3; do
      apt_update && return 0
      log_excerpt /tmp/pkg.log 5
      [ "$try" -lt 3 ] || return 1
      echo "     apt-get update failed (attempt $try/3), retrying in $((try * 20))s"
      sleep $((try * 20))
    done
  }
  # Named as the environment, so a red run is not read as a Wagoe defect.
  apt_unreachable() {
    fail "ENVIRONMENT: the Ubuntu package mirrors are unreachable from this runner (apt-get update), not a Wagoe defect. Rerun the job."
  }
  SOURCES=/etc/apt/sources.list.d/ubuntu.sources
  if [ -n "${APT_MIRROR:-}" ] && [ -f "$SOURCES" ]; then
    cp "$SOURCES" /tmp/ubuntu.sources.orig
    # security.ubuntu.com too: the mirror serves the security pocket, and left
    # on Canonical it failed the mirror run on its own (BOU-1045).
    sed -i -e "s|http://archive.ubuntu.com/ubuntu|$APT_MIRROR|" \
           -e "s|http://security.ubuntu.com/ubuntu|$APT_MIRROR|" "$SOURCES"
    if ! apt_update_retried; then
      echo "     NOTE: $APT_MIRROR failed, falling back to archive.ubuntu.com"
      cp /tmp/ubuntu.sources.orig "$SOURCES"
      apt_update_retried || apt_unreachable
    fi
  else
    apt_update_retried || apt_unreachable
  fi
  # The packages come from the same mirrors, so the same pauses and label.
  pkg_install() {
    local try
    for try in 1 2 3; do
      apt-get install -y -qq $APT_OPTS "$@" >/tmp/pkg.log 2>&1 && return 0
      [ "$try" -lt 3 ] && sleep $((try * 20))
    done
    log_excerpt /tmp/pkg.log 5
    grep -qE "Failed to fetch|Temporary failure resolving|Could not connect|Connection failed" /tmp/pkg.log \
      && fail "ENVIRONMENT: the Ubuntu package mirrors failed during apt-get install $*, not a Wagoe defect. Rerun the job."
    fail "apt-get install $* failed"
  }
elif command -v dnf >/dev/null 2>&1; then
  PKG=dnf; EXPECT_HINT="dnf install"
  pkg_install() { dnf install -y -q "$@" >/tmp/pkg.log 2>&1 || { log_excerpt /tmp/pkg.log 5; fail "dnf install $* failed"; }; }
elif command -v pacman >/dev/null 2>&1; then
  PKG=pacman; EXPECT_HINT="pacman -S"
  # --disable-sandbox: pacman cannot initialise its seccomp sandbox under qemu
  # emulation ("error restricting syscalls via seccomp: 22"), which is how Arch
  # is reached from an Apple Silicon host. Without it every pacman call fails.
  PAC_FLAGS="--noconfirm --disable-sandbox"
  # -Syu, not -Sy: Arch supports no partial upgrade. -Sy then -S curl pulled
  # openssl 4 under a pacman linked to libcrypto.so.3 and refused (#1000).
  pacman -Syu $PAC_FLAGS >/tmp/pkg.log 2>&1 \
    || { log_excerpt /tmp/pkg.log 5; fail "pacman -Syu failed"; }
  pkg_install() { pacman -S $PAC_FLAGS --needed "$@" >/tmp/pkg.log 2>&1 || { log_excerpt /tmp/pkg.log 5; fail "pacman -S $* failed"; }; }
else
  fail "no supported package manager (apt-get/dnf/pacman) in this image"
fi
echo "     package manager: $PKG"
pkg_install curl ca-certificates

# ── 1. bare image: prerequisites must be reported, not delegated ────────────
echo "[1/12] prerequisite detection on a bare image"
set +e
PREREQ_OUT="$(bash /repo/scripts/install.sh 2>&1)"
PREREQ_RC=$?
set -e
[ "$PREREQ_RC" -eq 0 ] && fail "installer succeeded on a bare image; it cannot have checked prerequisites"
grep -qi "missing required tool" <<<"$PREREQ_OUT" \
  || fail "no actionable prerequisite message. Got: $(tail -3 <<<"$PREREQ_OUT")"
# Distro-specific on purpose: telling a Fedora user to run apt-get is a dead
# end, and asserting on any-install-command-at-all would not catch it.
grep -qi -- "$EXPECT_HINT" <<<"$PREREQ_OUT" \
  || fail "prerequisite message does not name a $PKG install command (expected: $EXPECT_HINT). Got: $(tail -3 <<<"$PREREQ_OUT")"
ok "names the missing tools and the $PKG command to install them"

# ── 2. install ──────────────────────────────────────────────────────────────
echo "[2/12] install.sh"
pkg_install git unzip zip which zsh fish
if [ "$PKG" = pacman ]; then
  # install.sh:122 installs the JVM with a plain `pacman -S`, and pacman cannot
  # sandbox inside this container: under qemu it fails with "restricting
  # syscalls via seccomp: 22", and on an ARM-native Arch image with "Landlock is
  # not supported by the kernel". Both are Docker-environment limits, not Wagoe
  # defects — a real Arch box has neither.
  #
  # Pre-satisfying java lets the REST of the Arch path be tested (OS detection,
  # prerequisite hint, Clojure CLI, bb, bbin, the CLI itself, and the whole
  # project funnel), all of which use generic installers rather than pacman.
  echo "     NOTE: pre-installing the JVM, so install.sh skips its pacman JVM"
  echo "           step. That single step is NOT under test on this image."
  pkg_install jdk-openjdk
fi
T0=$(date +%s)
bash /repo/scripts/install.sh >/tmp/install.log 2>&1 || {
  log_excerpt /tmp/install.log 20; fail "install.sh exited non-zero"; }
for t in java clojure bb wagoe; do
  bash -ic "command -v $t" >/dev/null 2>&1 || fail "$t not on PATH after install"
done
# Separate assert, separate message. install.sh installs this one with `|| true`
# and reports "AI agent tooling installed" either way, so a failed bbin clone is
# silent here and resurfaces at step 8 as "(go) failed" — which sends you to
# debug the application. Say it where it happened.
bash -ic "command -v clj-nrepl-eval" >/dev/null 2>&1 \
  || fail "clj-nrepl-eval not on PATH after install (install.sh installs it with || true, so this is a failed bbin install, not a Wagoe defect — usually GitHub throttling)"
# Name the tag. In released mode it IS the thing under test, and a red cell that
# does not say which release it tested sends the reader to the Actions log to
# find out. install.sh resolves it from GitHub at install time, so it is not
# derivable from this checkout.
# install.sh colours that line and ends it with an ellipsis, so the raw match is
# "1.0.0-beta-5...<ESC>[0m". Strip both, or the tag reported is not a tag.
# `|| true` is load-bearing under `set -euo pipefail`: a grep that matches
# nothing exits 1, and the exit status of a command substitution is the
# assignment/s, so a changed install.sh message would kill the run here with no
# output at all. Reporting an unknown tag is the correct failure for a cosmetic
# line.
WAGOE_TAG=$(grep -oE "Installing wagoe CLI @ .*" /tmp/install.log \
              | head -1 \
              | sed -E "s/.*@ //; s/\x1B\[[0-9;]*[a-zA-Z]//g; s/[.[:space:]]+$//" || true)
ok "installed; java, clojure, bb, wagoe all resolve (published tag: ${WAGOE_TAG:-unknown})"

# Parallel Maven reads in tools.deps intermittently die with a HashMap cast
# error (BOU-643). The CLI takes no env var for -Sthreads, so a wrapper first on
# PATH adds it, as scripts/ci-resolve-deps.sh does for the other CI jobs.
REAL_CLOJURE=$(bash -ic "command -v clojure")
mkdir -p /root/.smoke-bin
printf "#!/usr/bin/env bash\nexec %q -Sthreads 1 \"\$@\"\n" "$REAL_CLOJURE" >/root/.smoke-bin/clojure
chmod +x /root/.smoke-bin/clojure
echo "export PATH=/root/.smoke-bin:\$PATH" >>/root/.bashrc
[ "$(bash -ic "command -v clojure")" = /root/.smoke-bin/clojure ] \
  || fail "the serial-resolution clojure wrapper is not first on PATH"

# ── 3. generate a project ───────────────────────────────────────────────────
# worktree: drive the CLI out of the copied checkout, so the generator under
#           test is this branch.
# released: use the `wagoe` on PATH, which install.sh built from the latest
#           published tag. That wrapper is the whole point of this mode — it
#           runs the templates in that tag, which is where BOU-402 lived.
echo "[3/12] wagoe new my-app  (target: $TARGET)"
#
# A hyphenated name on purpose: it is the name in every doc and post, and
# `wagoe new my-app` once wrote my_app.* namespaces that failed lint (BOU-602).
cd /root
if [ "$TARGET" = worktree ]; then
  cp -r /repo /work
  # The installed `wagoe` becomes this checkout, so the documented flow in
  # step 5 can call it verbatim. The wrapper also points the new project at
  # /work and fails if any com.wagoe pin survives.
  ln -sf /repo/scripts/lib/wagoe-worktree "$(bash -ic "command -v wagoe")"
fi
bash -ic "wagoe new my-app" </dev/null >/tmp/new.log 2>&1 \
  || { log_excerpt /tmp/new.log 20; fail "wagoe new failed"; }
cd /root/my-app
grep -vE "^\s*;;" resources/conf/dev/config.edn | grep -q ":wagoe/sqlite" \
  || fail "generated project does not default to sqlite (BOU-228)"
ok "project generated, defaults to sqlite"

if [ "$TARGET" = worktree ]; then
  # scripts/lib/wagoe-worktree has rewritten the pins and asserted that none
  # survived. Assert on what is LEFT, not on what is present: one com.wagoe pin
  # still on a published version is enough to test released code while the run
  # reports success.
  grep -qE "com\.wagoe/[a-z0-9-]+[[:space:]]*\{:mvn/version" deps.edn bb.edn \
    && fail "a com.wagoe dep is still on a published version, so this run would test the release"
  LEFT=$(grep -c ":mvn/version" deps.edn || true)
  ok "no com.wagoe dep left on a published version ($LEFT third-party pins untouched)"
else
  # The mirror image, and it has to be asserted rather than assumed. A run that
  # silently picked up a :local/root would report a green release while proving
  # only that the working tree is fine — the exact blindness this mode exists to
  # remove. Assert a published pin is actually present too: a template that
  # stopped emitting com.wagoe deps would satisfy a no-:local/root check alone.
  for f in deps.edn bb.edn; do
    LOCAL=$(grep -oE "com\.wagoe/[a-z0-9-]+[[:space:]]*\{:local/root" "$f" || true)
    [ -z "$LOCAL" ] \
      || fail "$f points com.wagoe deps at a local checkout, so this run would NOT test the release:
$LOCAL"
  done
  PINNED=$(grep -cE "com\.wagoe/[a-z0-9-]+[[:space:]]*\{:mvn/version" deps.edn || true)
  [ "${PINNED:-0}" -ge 1 ] \
    || fail "deps.edn pins no published com.wagoe artifact at all — nothing released is under test"
  ok "every com.wagoe dep is a published version ($PINNED in deps.edn)"
fi

# ── 4. is a project nobody has touched green? ───────────────────────────────
# Step 8 runs `bb check` after quickstart scaffolded a module, and never on the
# project as generated. That is how `wagoe new my-app` shipped my_app.*
# namespaces clj-kondo warns on: 1.0.0 was red before anyone wrote a line
# (BOU-602). With .env loaded the documented way: the config doctor in it
# requires JWT_SECRET.
echo "[4/12] bb check on a fresh project"
set +e
bash -ic "cd /root/my-app && source .env && bb check --ci" >/tmp/check-fresh.log 2>&1
CHECK_RC=$?
set -e
[ "$CHECK_RC" -eq 0 ] \
  || { cat /tmp/check-fresh.log; fail "bb check failed on a project fresh from wagoe new (BOU-602)"; }
grep -qE "Summary: .*0 failed" /tmp/check-fresh.log \
  || { grep -E "Summary" /tmp/check-fresh.log | head -3
       fail "bb check exited 0 but its summary does not say 0 failed"; }
ok "gates pass on the generated project"

# ── 5. the documented first run, verbatim ───────────────────────────────────
# Everything else here starts the app with `set -a; . ./.env; set +a`. The
# quickstart page says `source .env`, and 1.0.0 wrote .env without `export`, so
# the documented path failed with a missing JWT_SECRET while this script passed
# (BOU-601). So: run the block the page renders, read from the page, in each
# shell we claim. env -i, because this shell sourced nothing yet but a leaked
# variable would make the test pass without the fix.
echo "[5/12] documented first run in bash, zsh and fish"
QS=/repo/docs/modules/getting-started/pages/quickstart.adoc
FLOW=$(sed -n "/^\/\/ tag::first-run\[\]/,/^\/\/ end::first-run\[\]/p" "$QS" \
         | sed -n "/^----$/,/^----$/p" | grep -v "^----$" || true)
grep -q "source .env" <<<"$FLOW" \
  || fail "no first-run block with source .env in $QS (the tag::first-run region)"
FLOW_PATH=$(bash -ic "printf %s \"\$PATH\"")
for sh in bash zsh fish; do
  mkdir -p "/root/flow-$sh"
  cd "/root/flow-$sh"
  env -i HOME=/root PATH="$FLOW_PATH" TERM=dumb "$sh" -c "$FLOW" </dev/null >"/tmp/flow-$sh.log" 2>&1 &
  FLOW_PID=$!
  # Generous: the first shell downloads every dependency.
  for _ in $(seq 1 300); do
    (echo > /dev/tcp/127.0.0.1/7888) 2>/dev/null && break
    kill -0 "$FLOW_PID" 2>/dev/null || break
    sleep 2
  done
  (echo > /dev/tcp/127.0.0.1/7888) 2>/dev/null \
    || { log_excerpt "/tmp/flow-$sh.log" 25; fail "$sh: the documented flow never opened the nREPL"; }
  bash -ic "clj-nrepl-eval -p 7888 \"(go)\"" >"/tmp/flow-$sh-go.log" 2>&1 || true
  # Computed, because clj-nrepl-eval echoes its input and exits 0 when (go) threw.
  bash -ic "clj-nrepl-eval -p 7888 \"(str (quote system-up=) (some? integrant.repl.state/system))\"" \
    >"/tmp/flow-$sh-up.log" 2>&1 || true
  grep -q "system-up=true" "/tmp/flow-$sh-up.log" \
    || { log_excerpt "/tmp/flow-$sh-go.log" 20
         fail "$sh: (go) did not start the system after the documented flow (BOU-601: did source .env export JWT_SECRET?)"; }
  CODE=000
  for _ in $(seq 1 45); do
    CODE=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 http://localhost:3000/api-docs/ || true)
    [ "$CODE" != "000" ] && break
    sleep 2
  done
  [ "$CODE" = "200" ] || { log_excerpt "/tmp/flow-$sh.log" 25; fail "$sh: /api-docs/ returned $CODE, expected 200"; }
  # Free 7888 and 3000 for the next shell and for step 10.
  bash -ic "clj-nrepl-eval -p 7888 \"(System/exit 0)\"" >/dev/null 2>&1 || true
  wait "$FLOW_PID" 2>/dev/null || true
  for _ in $(seq 1 30); do
    (echo > /dev/tcp/127.0.0.1/7888) 2>/dev/null || (echo > /dev/tcp/127.0.0.1/3000) 2>/dev/null || break
    sleep 1
  done
  ok "$sh: the quickstart block starts the system and serves /api-docs/"
done
cd /root/my-app

# ── optional: enable an AI provider before quickstart (BOU-414) ─────────────
# SMOKE_AI runs `bb setup --ai-provider <x>` here, in the order BOU-414
# reproduced: setup writes :wagoe/ai-service into :active, quickstart keeps an
# existing config (BOU-228), and the boot below then has to wire the module.
# beta-6 and beta-7 shipped projects this bricked — wagoe-ai sat only in the
# :mcp alias, and (go) died on a wiring namespace missing from the classpath.
# No Ollama server runs here; wiring is what boots, the first call is not made.
if [ -n "${SMOKE_AI:-}" ]; then
  bash -ic "bb setup --database sqlite --ai-provider ${SMOKE_AI}" >/tmp/setup-ai.log 2>&1 \
    || { log_excerpt /tmp/setup-ai.log 20; fail "bb setup --ai-provider ${SMOKE_AI} exited non-zero"; }
  grep -vE "^\s*;;" resources/conf/dev/config.edn | grep -q ":wagoe/ai-service" \
    || fail "setup accepted --ai-provider ${SMOKE_AI} but wrote no :wagoe/ai-service key — this cell would be checking nothing"
  ok "AI provider ${SMOKE_AI} enabled in config"
fi

# ── 6. quickstart ───────────────────────────────────────────────────────────
echo "[6/12] bb quickstart"
set -a; . ./.env 2>/dev/null || true; set +a
# The scaffolder is injected via -Sdeps at a hardcoded version rather than read
# from deps.edn, so the :local/root rewrite above cannot reach it. Without this
# the scaffolding step silently runs the released scaffolder — which is exactly
# what the released target wants, so only worktree sets it.
if [ "$TARGET" = worktree ]; then
  export WAGOE_SCAFFOLDER_ROOT=/work/libs/scaffolder
fi
bash -ic "bb quickstart" </dev/null >/tmp/quickstart.log 2>&1 \
  || { log_excerpt /tmp/quickstart.log 25; fail "bb quickstart exited non-zero"; }
# A failed sample-module step exits 0, so ask the log.
if quickstart_failed_steps /tmp/quickstart.log; then
  echo "SMOKE FAILURE: bb quickstart completed with a failed step"
  exit 1
fi
grep -vE "^\s*;;" resources/conf/dev/config.edn | grep -q ":wagoe/sqlite" \
  || fail "quickstart overwrote the working config (BOU-228)"
ok "completed without clobbering the config"

# ── 7. the scaffolded migration must actually apply ─────────────────────────
# `bb quickstart` reports 8/8 Done even when zero migrations run, which is how
# BOU-256 stayed hidden: the sample module had no table.
echo "[7/12] scaffolded migration applied"
if ls migrations/*.sql >/dev/null 2>&1; then
  STATUS="$(bash -ic "bb migrate status" 2>&1 || true)"
  APPLIED="$(grep -oE "Applied migrations: [0-9]+" <<<"$STATUS" | grep -oE "[0-9]+" | tail -1)"
  [ "${APPLIED:-0}" -ge 1 ] \
    || fail "migrations/ has files but migratus applied ${APPLIED:-0} (BOU-256: filename must be <id>-<name>.up.sql)"
  ok "migratus applied ${APPLIED} migration(s)"
else
  fail "quickstart scaffolded no migration at all"
fi

# ── 8. do the gates pass on what the scaffolder just produced? ──────────────
# `bb quickstart` above scaffolds a sample module, and AGENTS.md tells the user
# to run `bb check`. Nobody had ever run both: this script stopped before
# `bb check`, and BOU-264 verified `bb check` on a bare project with no module
# in it. The combination was the gap, and it hid untagged deftests, an
# `(is true)`, 36 lint warnings, a protocol method declared twice, and a service
# calling a repository method that did not exist (BOU-267).
echo "[8/12] bb check on the scaffolded module"
# --ci is load-bearing. Without it `bb check` prints its ✗ lines and still exits
# 0 — it only calls System/exit on failure when :ci is set (check.clj). The
# first version of this step omitted it and was therefore a gate that could
# never fail; measured on a project with two real violations:
#   bb check      -> exit 0, "7 passed, 2 failed"
#   bb check --ci -> exit 1, "7 passed, 2 failed"
set +e
bash -ic "cd /root/my-app && bb check --ci" >/tmp/check.log 2>&1
CHECK_RC=$?
set -e
# Print the whole log, not the ✗ lines. A gate names the violation underneath
# the ✗, and filtering it out left a red nightly saying only "Ports / hexagonal".
[ "$CHECK_RC" -eq 0 ] \
  || { cat /tmp/check.log
       fail "bb check failed on a freshly scaffolded module (BOU-267)"; }
# Assert the summary too, not only the exit code. One exit code is exactly what
# hid this, and a future change to when --ci exits would silently disarm the
# step again.
grep -qE "Summary: .*0 failed" /tmp/check.log \
  || { grep -E "Summary" /tmp/check.log | head -3
       fail "bb check exited 0 but its summary does not say 0 failed"; }
# 1.3.0 and earlier print "framework-only check(s)", which the released-tag
# jobs see; drop the alternative once 1.4.0 is the released tag
grep -qE "Skipped [0-9]+ (framework-only )?check\(s\):" /tmp/check.log \
  || fail "bb check did not report the framework-only checks it skipped (BOU-264)"
ok "gates pass, and the skipped framework-only checks are named"

# ── 9. can you create the admin user you are told to create? ────────────────
# Added after BOU-266: `bb create-admin` could not create a user at all — the
# :user-cli alias ran the CLI through -e, so clojure.main swallowed the `create`
# verb and the CLI rejected --email as an unknown global option. Nothing caught
# it, because this script stopped at "app serves HTTP" and the tests for the
# user CLI call run-cli! directly with a well-formed vector, which is precisely
# the step the alias got wrong. Assert on the outcome, not the exit code.
# (No apostrophes below: this whole body is a single-quoted docker argument.)
echo "[9/12] bb create-admin"
ADMIN_PW="Str0ng-Dev-Pass-x9"
set +e
printf "%s\n%s\n" "$ADMIN_PW" "$ADMIN_PW" \
  | bash -ic "cd /root/my-app && set -a && . ./.env && set +a && bb create-admin --email admin@demo.test --name Admin" \
    >/tmp/admin.log 2>&1
ADMIN_RC=$?
set -e
# Exit code AND the exact success line. Neither alone is enough: the first
# version of this check grepped case-insensitively for "created successfully",
# which matches a DDL log line the user CLI emits while initialising the schema
# — so it passed with the BOU-266 bug still present, printing "Failed to create
# admin user." two lines above its own ok. Assert on what the command reports
# about itself, not on words that appear somewhere in its output.
[ "$ADMIN_RC" -eq 0 ] \
  || { grep -iE "^Error:|^Details:|Failed to create" /tmp/admin.log | head -3
       fail "bb create-admin exited $ADMIN_RC (BOU-266: the :user-cli alias must pass the verb through)"; }
grep -q "Admin user created successfully" /tmp/admin.log \
  || { log_excerpt /tmp/admin.log 5
       fail "bb create-admin exited 0 without reporting that it created the user"; }
ok "admin user created"

# ── 10. does it actually serve? ──────────────────────────────────────────────
echo "[10/12] app serves HTTP"
bash -ic "cd /root/my-app && set -a && . ./.env && set +a && clojure -M:repl" >/tmp/repl.log 2>&1 &
for _ in $(seq 1 90); do (echo > /dev/tcp/127.0.0.1/7888) 2>/dev/null && break; sleep 2; done
(echo > /dev/tcp/127.0.0.1/7888) 2>/dev/null || { log_excerpt /tmp/repl.log 25; fail "nREPL never came up"; }
bash -ic "clj-nrepl-eval -p 7888 \"(go)\"" >/tmp/go.log 2>&1 || { log_excerpt /tmp/go.log 15; fail "(go) failed"; }

# With SMOKE_AI set, ask the system about the module *before* probing HTTP.
# clj-nrepl-eval exits 0 even when (go) threw, so a wiring failure otherwise
# surfaces as a downstream "/api-docs/ returned 000" that names nothing.
# Computed value, not a literal: clj-nrepl-eval echoes its input, so grepping
# for text the expression contains would always match.
if [ -n "${SMOKE_AI:-}" ]; then
  bash -ic "clj-nrepl-eval -p 7888 \"(str (quote ai-wired=) (some? (get integrant.repl.state/system :wagoe/ai-service)))\"" >/tmp/ai-wired.log 2>&1 \
    || { log_excerpt /tmp/ai-wired.log 10; fail "could not ask the running system about :wagoe/ai-service"; }
  grep -q "ai-wired=true" /tmp/ai-wired.log \
    || { echo "--- (go) output: ---"; log_excerpt /tmp/go.log 15
         fail "(go) did not put :wagoe/ai-service in the system — the enabled module did not wire (BOU-414)"; }
  ok "AI service wired into the running system"
fi
CODE=000
for _ in $(seq 1 45); do
  # `|| true`, not `|| echo 000`: on connection refused curl already prints 000
  # via -w AND exits non-zero, so `|| echo 000` yields "000000" — which is not
  # equal to "000", breaking the retry loop on the first attempt and failing
  # with a nonsense status.
  CODE=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 http://localhost:3000/api-docs/ || true)
  [ "$CODE" != "000" ] && break
  sleep 2
done
[ "$CODE" = "200" ] || { log_excerpt /tmp/repl.log 25; fail "/api-docs/ returned $CODE, expected 200"; }
ok "/api-docs/ returned 200"

# Signed in as that admin, open every page the web UI links to, then each again
# with odd parameters. Until BOU-923 this script never opened a /web page, and
# 1.1.0 shipped a users page that answered 500 on SQLite and a create-user flow
# that landed on a 404 (BOU-919, BOU-920).
bb /repo/scripts/web_crawl.clj http://localhost:3000 admin@demo.test "$ADMIN_PW" >/tmp/crawl.log 2>&1 \
  || { grep "^FAIL" /tmp/crawl.log | head -20; log_excerpt /tmp/repl.log 25
       fail "a web page answered 4xx or 5xx (see FAIL lines above)"; }
ok "$(head -1 /tmp/crawl.log)"


# ── does the module quickstart scaffolded serve anything? ───────────────────
# The check above only proves that *some* server is up. /api-docs/ is served by
# the framework and answers 200 in a project with no module in it at all, which
# is how scaffold -> integrate -> dead code survived for months: quickstart
# reported 8/8 Done and this script reported success while /api/v1/tasks was a
# 404 (BOU-309, BOU-310, BOU-311).
#
# The path comes from the ENTITY, not the module: quickstart passes
# --module-name tasks --entity Task, and the scaffolder pluralises the entity.
# Change either in quickstart.clj and this URL has to change with it.
#
# Retried, and only while the status is 000. Every route is compiled in one pass
# inside init-key :wagoe/http-handler, so once /api-docs/ answers, this route
# exists or never will — a 404 is an answer and must not be retried away. What
# is not inherited from the loop above is latency: this is the first request
# through the /api/v1 pipeline, all of it cold, on an emulated matrix cell.
MODULE_CODE=000
for _ in $(seq 1 10); do
  MODULE_CODE=$(curl -s -o /tmp/tasks.json -w "%{http_code}" --max-time 10 http://localhost:3000/api/v1/tasks || true)
  [ "$MODULE_CODE" != "000" ] && break
  sleep 2
done
# `|| true` on every read of the body file. curl writes no file at all when it
# never gets a response, and a bare `head` on a missing file is a non-zero exit
# under `set -e` — which killed the script inside its own failure branch,
# printing a head: error and no SMOKE FAILURE line.
body_() { head -c 400 /tmp/tasks.json 2>/dev/null || true; echo; }
case "$MODULE_CODE" in
  # 401 is a mounted route: generated APIs require a signed-in user (BOU-539).
  2*|401) ;;
  404) log_excerpt /tmp/repl.log 25
       fail "/api/v1/tasks returned 404 — quickstart scaffolded and integrated the module, but nothing mounted its routes" ;;
  000) log_excerpt /tmp/repl.log 25
       fail "/api/v1/tasks never answered within 10 attempts" ;;
  *)   body_; log_excerpt /tmp/repl.log 25
       fail "/api/v1/tasks returned $MODULE_CODE, expected 2xx or 401" ;;
esac
# The status alone is not the assertion. Assert on the body too: a handler that
# is mounted but returns nothing usable is not a module that serves.
head -c 1 /tmp/tasks.json 2>/dev/null | grep -qE "[[{]" \
  || { body_; fail "/api/v1/tasks returned $MODULE_CODE but the body is not JSON"; }
# The control. Today the router installs a default 404 handler, so this holds in
# the broken state too — it does not discriminate. It guards the future: a
# catch-all, or a prefix mounted too greedily, would satisfy both asserts above.
NOPE=$(curl -s -o /dev/null -w "%{http_code}" --max-time 10 http://localhost:3000/api/v1/not-a-module || true)
[ "$NOPE" = "404" ] \
  || fail "/api/v1/not-a-module returned $NOPE instead of 404 — an unknown path must not be served"
ok "/api/v1/tasks returned $MODULE_CODE with a JSON body, and unknown paths still 404"

# ── are the devtools the docs point at on the classpath? ────────────────────
# devtools ships the WGE error pipeline, (fix!) and the dashboard, and until
# BOU-318 it reached generated projects nowhere: not in :deps, not in the :repl
# alias, not in the module catalogue. Loading it through the REPL that is
# already running is the assert — a classpath grep would pass on a jar that
# cannot load.
#
# The value asserted on is COMPUTED, not a literal in the expression. The first
# version evaluated `(require ...) :loaded` and grepped for :loaded, which
# clj-nrepl-eval echoes back as part of the code it was given: the step passed
# with devtools removed from the template entirely. A count cannot be echoed.
bash -ic "clj-nrepl-eval -p 7888 \"(do (require (quote wagoe.devtools.core.error-classifier)) (str (quote devtools-classify=) (some? (resolve (quote wagoe.devtools.core.error-classifier/classify)))))\"" \
  >/tmp/devtools.log 2>&1 || { log_excerpt /tmp/devtools.log 15
                               fail "wagoe.devtools is not loadable in the generated project (deps.edn :repl alias)"; }
grep -qE "devtools-classify=true" /tmp/devtools.log \
  || { log_excerpt /tmp/devtools.log 15
       fail "wagoe.devtools did not load — classify does not resolve"; }
T1=$(date +%s)
ok "wagoe-devtools loads from the :repl alias"

# ── do the REPL helpers quickstart names exist? ─────────────────────────────
# `bb quickstart` closes with "run (status), run (commands)". Both lived only
# in the dev/repl/user.clj of this monorepo: the generated one was thirteen
# lines of go/reset/halt, so the first instruction a new user follows answered
# "Unable to resolve symbol: status" (BOU-319).
#
# This is the step the released target exists for. BOU-319 fixed the template on
# main and this assertion has passed ever since — on the working tree. The tag
# users actually install kept generating the thirteen-line version for another
# three weeks, and no run was configured to notice (BOU-402).
#
# Asserted on a computed value again — clj-nrepl-eval echoes the code it is
# given, so any literal in the expression is already in the output. The
# dashboard box is drawn by devtools from the running system.
#
# The exit code is not the assert. clj-nrepl-eval returns 0 for an eval that
# errored — against 1.0.0-beta-5 it exits 0 and prints "No such var:
# user/status" — so the `|| fail` below catches a broken connection and nothing
# else. What discriminates is whether the dashboard is in the output.
bash -ic "clj-nrepl-eval -p 7888 \"(with-out-str (user/status))\"" >/tmp/status.log 2>&1 \
  || { log_excerpt /tmp/status.log 15; fail "could not reach the nREPL to evaluate (status)"; }
grep -q "Wagoe Dev" /tmp/status.log \
  || { log_excerpt /tmp/status.log 15
       fail "(status) printed no dashboard — it does not exist, or resolved to something that is not the devtools helper"; }
# Asked of the system rather than read off the dashboard. The dashboard draws a
# fixed-width box and `pad-right` truncates any line that would push the border
# out — by design, and the module list is the line that routinely overflows. One
# extra module (SMOKE_AI=ollama) elided the list at "admin, admin-only, ai,
# email-queue, t..." and this assertion read the cut-off `tasks` as a module that
# was not running, while the same output said "33 components, 0 errors".
bash -ic "clj-nrepl-eval -p 7888 \"(user/modules)\"" >/tmp/modules.log 2>&1 \
  || { log_excerpt /tmp/modules.log 15; fail "could not reach the nREPL to evaluate (modules)"; }
grep -q "tasks" /tmp/modules.log \
  || { log_excerpt /tmp/modules.log 15
       fail "(modules) does not list the scaffolded module among the running ones"; }
bash -ic "clj-nrepl-eval -p 7888 \"(with-out-str (user/commands))\"" >/tmp/commands.log 2>&1 \
  || { log_excerpt /tmp/commands.log 15; fail "(commands) threw"; }
grep -q "SYSTEM:" /tmp/commands.log \
  || { log_excerpt /tmp/commands.log 15; fail "(commands) printed no palette"; }
ok "(status), (modules) and (commands) work in the generated project"

# ── does a bad request explain itself? ──────────────────────────────────────
# A validation failure used to answer "Validation failed" and nothing else. The
# pipeline that names the WGE code and the fix lived in devtools, which reached
# no downstream classpath, and its classifier did not recognise
# :validation-error — the type every Wagoe handler raises (BOU-321).
#
# POST /auth/login with an empty body: coercion rejects it before any handler
# runs, which is the error path a beginner meets first. Not the scaffolded
# module: it requires a signed-in user, so it answers 401 before any body.
LOGIN_CODE=$(curl -s -o /tmp/badreq.json -w "%{http_code}" --max-time 10 \
                  -X POST -H "Content-Type: application/json" -d "{}" \
                  http://localhost:3000/api/v1/auth/login || true)
case "$LOGIN_CODE" in
  400) ;;
  *)   head -c 400 /tmp/badreq.json 2>/dev/null; echo
       fail "POST /api/v1/auth/login with an empty body returned $LOGIN_CODE, expected 400" ;;
esac
grep -q "WGE-" /tmp/badreq.json \
  || { head -c 600 /tmp/badreq.json 2>/dev/null; echo
       fail "the 400 carries no WGE code — dev error enrichment is not wired in a generated project"; }
# The enrichment is dev-only. Nothing here can run the app as production — the
# generated project has no prod config — so the negative is asserted in
# wagoe.platform.shell.http.reitit-router-test and interceptors-test instead,
# with the profile the wiring passes through.
ok "a malformed request answers 400 with a WGE code"

# ── 11. is there anywhere to type (go)? ──────────────────────────────────────
# `bb repl` started a headless nREPL server and nothing else, so the quickstart
# instruction "start the REPL and eval (go)" left a user staring at one line of
# output with no prompt (BOU-403). --port is not incidental: 7888 is taken by
# the system started above, and forwarding it proves the task passes
# *command-line-args*, which the old :task could not.
#
# No apostrophes or single quotes below: this whole script body is one
# single-quoted string handed to docker, and either would terminate it.
echo "[11/12] bb repl gives a prompt"
printf "(+ 1 2)\n:repl/quit\n" \
  | bash -ic "cd /root/my-app && set -a && . ./.env && set +a && bb repl --port 7999" \
    >/tmp/replprompt.log 2>&1 || true
# Order matters. A task that drops *command-line-args* never sees --port, so it
# reaches for 7888, which the system above is already holding, and dies at bind
# before it can demonstrate anything about prompts. Checking that first means
# the first failure names the actual defect instead of a symptom of it.
if grep -q "Address already in use" /tmp/replprompt.log; then
  log_excerpt /tmp/replprompt.log 20
  fail "bb repl ignored --port and collided with the running system — the task drops *command-line-args* (BOU-403)"
fi
grep -q "nREPL server started on port 7999" /tmp/replprompt.log \
  || { log_excerpt /tmp/replprompt.log 20
       fail "bb repl did not forward --port to nREPL"; }
grep -q "user=>" /tmp/replprompt.log \
  || { log_excerpt /tmp/replprompt.log 20
       fail "bb repl printed no prompt — headless again, nowhere to eval (go) (BOU-403)"; }
grep -q "user=> 3" /tmp/replprompt.log \
  || { log_excerpt /tmp/replprompt.log 20
       fail "bb repl showed a prompt but did not evaluate (+ 1 2)"; }
ok "prompt evaluates, and --port reached nREPL"

# ── 12. do the AI commands work against a provider? ─────────────────────────
# AI commands were tested only up to the shell-out (BOU-405). The stub answers
# each command with a value its request does not name, so the output shows it
# only if the reply was parsed (BOU-828). Skipped with SMOKE_AI: a provider in
# config.edn outranks the env var.
if [ -z "${SMOKE_AI:-}" ]; then
  echo "[12/12] the AI commands against a stub provider"
  cat >/tmp/ai-stub.clj <<"STUB"
(ns ai-stub
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as server]))

;; Each answer carries a value the request does not, so a command shows it
;; only if it parsed the reply.
(def spec-answer
  (json/generate-string
   {:module-name "product"
    :entities    [{:name "Product" :fields [{:name "name" :type "string"}
                                            {:name "price" :type "decimal"}]}]
    :project-name "stub-shop"
    :database     "sqlite"
    :payment      "mollie"}))

(defn- test-answer [user]
  (let [source-ns (second (re-find #"\(ns\s+([^\s()]+)" user))]
    (str "```clojure\n"
         "(ns " source-ns "-test\n"
         "  (:require [clojure.test :refer [deftest is]]))\n\n"
         "(deftest stub-answer-test\n"
         "  (is (= 3 (+ 1 2))))\n"
         "```")))

(defn- answer
  "The reply to the command whose system prompt is `system`."
  [system user]
  (condp #(str/includes? %2 %1) system
    "explain a Clojure/Wagoe stack trace" "Cause: stub-explained. Fix: none needed."
    "Kaocha-compatible test namespace"    (test-answer user)
    "into HoneySQL format"                (json/generate-string
                                           {:honeysql    "{:select [:price] :from [:products] :where [:= :name \"stub-name\"]}"
                                            :explanation "stub-explanation"})
    "developer guide"                     "# stub-docs\n\nWritten by the stub."
    "admin entity configuration"          "{:stub-widgets {:label \"Stub widgets\" :table-name :stub_widgets :fields {:name {:type :string}}}}"
    spec-answer))

(server/run-server
 (fn [{:keys [uri body]}]
   ;; Any other path is the 404 a real endpoint gives a malformed URL.
   (if (= uri "/v1/chat/completions")
     (let [messages (:messages (json/parse-string (slurp body) true))
           content  #(str/join "\n" (keep (fn [m] (when (= % (:role m)) (:content m))) messages))]
       {:status  200
        :headers {"Content-Type" "application/json"}
        :body    (json/generate-string
                  {:choices [{:message {:content (answer (content "system") (content "user"))}
                              :finish_reason "stop"}]
                   :usage   {:total_tokens 42}})})
     {:status 404 :body (str "no route " uri)}))
 {:port 8123})
@(promise)
STUB
  bash -ic "bb /tmp/ai-stub.clj" >/tmp/ai-stub.log 2>&1 &
  for _ in $(seq 1 30); do (echo > /dev/tcp/127.0.0.1/8123) 2>/dev/null && break; sleep 1; done
  (echo > /dev/tcp/127.0.0.1/8123) 2>/dev/null || { log_excerpt /tmp/ai-stub.log 20; fail "the stub provider never came up"; }
  export OPENAI_BASE_URL=http://127.0.0.1:8123
  # Same -Sdeps injection as the scaffolder in step 6.
  if [ "$TARGET" = worktree ]; then
    export WAGOE_AI_ROOT=/work/libs/ai
  fi

  bash -ic "cd /root/my-app && bb scaffold ai \"product module with name, price\" --yes" \
    </dev/null >/tmp/scaffold-ai.log 2>&1 \
    || { log_excerpt /tmp/scaffold-ai.log 25; fail "bb scaffold ai exited non-zero"; }
  [ -d /root/my-app/src/my_app/product ] \
    || { log_excerpt /tmp/scaffold-ai.log 25
         echo "product sources found: $(cd /root/my-app && find src -path "*/product/*" -name "*.clj" -print -quit)"
         fail "bb scaffold ai wrote no module under the project namespace, src/my_app/product (BOU-401)"; }
  ok "bb scaffold ai wrote src/my_app/product"

  # "n" at the confirmation: the summary is the assertion, and the config the
  # steps above verified stays as it is.
  printf "n\n" | bash -ic "cd /root/my-app && bb setup ai \"PostgreSQL with Stripe\"" \
    >/tmp/setup-ai-stub.log 2>&1 \
    || { log_excerpt /tmp/setup-ai-stub.log 30; fail "bb setup ai exited non-zero"; }
  grep -q "stub-shop" /tmp/setup-ai-stub.log && grep -q "mollie" /tmp/setup-ai-stub.log \
    || { log_excerpt /tmp/setup-ai-stub.log 30
         fail "bb setup ai did not show the provider answer: parsed and dropped, or never asked (BOU-401)"; }
  ok "bb setup ai summarised the provider answer"

  # One per remaining command, each its own way of reading the reply.
  ai_case() { # name, expected text, command
    bash -ic "cd /root/my-app && $3" </dev/null >"/tmp/ai-$1.log" 2>&1 \
      || { log_excerpt "/tmp/ai-$1.log" 25; fail "bb ai $1 exited non-zero"; }
    grep -qF -- "$2" "/tmp/ai-$1.log" \
      || { log_excerpt "/tmp/ai-$1.log" 25; fail "bb ai $1 did not show the provider answer ($2)"; }
    ok "bb ai $1 showed the provider answer"
  }
  printf "java.lang.NullPointerException\n\tat my_app.core.f(core.clj:1)\n" >/tmp/trace.txt
  ai_case explain "stub-explained" "bb ai explain --file /tmp/trace.txt"
  source_file=$(cd /root/my-app && find src/my_app/product -path "*/core/*" -name "*.clj" | sort | head -1)
  ai_case gen-tests "(deftest ^:unit stub-answer-test" "bb ai gen-tests $source_file"
  ai_case sql "stub-name" "bb ai sql \"prices of products named stub\""
  ai_case docs "# stub-docs" "bb ai docs --module src/my_app/product"
  ai_case admin-entity "Stub widgets" "bb ai admin-entity \"stub widgets with a name\" --yes && cat resources/conf/dev/admin/stub-widgets.edn"
else
  echo "[12/12] skipped: SMOKE_AI=${SMOKE_AI} puts a provider in config.edn, which outranks the stub"
fi

echo
if [ "$TARGET" = released ]; then
  echo "First-run smoke passed in $((T1-T0))s (install to serving app), target: released ${WAGOE_TAG:-unknown}."
else
  echo "First-run smoke passed in $((T1-T0))s (install to serving app), target: worktree."
fi
'
