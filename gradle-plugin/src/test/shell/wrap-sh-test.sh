#!/bin/sh
# Host test of the wrap.sh template (ADFA-7162): runs it under the shell named in $1 (default sh)
# with a fake $cmd that prints its argv. Usage: wrap-sh-test.sh [shell] [template]
set -u

shell=${1:-sh}
here=$(cd "$(dirname "$0")" && pwd)
template=${2:-$here/../../main/resources/cotg/wrap.sh}

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

pkg=com.example.app
data=$tmp/data/user/$(($(id -u) / 100000))/$pkg
marker=$data/cotg-jdwp
mkdir -p "$data" "$tmp/lib"

# The one change for the host: the data dirs live under $tmp instead of /data/user and /mnt/expand.
sed -e "s#/data/user/#$tmp/data/user/#" -e "s#/mnt/expand/#$tmp/mnt/expand/#g" "$template" >"$tmp/lib/wrap.sh"
grep -q "$tmp/data/user/" "$tmp/lib/wrap.sh" && grep -q "$tmp/mnt/expand/" "$tmp/lib/wrap.sh" || {
	echo "FAIL: template has no /data/user/ or /mnt/expand/ path to redirect"
	exit 1
}

printf '#!/bin/sh\nprintf "<%%s>\\n" "$@"\n' >"$tmp/cmd"
printf '#!/bin/sh\necho "<user-script>"\nexec "$@"\n' >"$tmp/user"
chmod +x "$tmp/cmd" "$tmp/user"

agent1=-Xplugin:libopenjdkjvmti.so
agent2=-agentpath:libjdwp.so=transport=dt_socket,server=n,suspend=y,address=127.0.0.1:41234

failures=0

run() {
	"$shell" "$tmp/lib/wrap.sh" "$tmp/cmd" "--nice-name=$1" "two words"
}

expect() {
	desc=$1
	actual=$2
	expected=$3
	if [ "$actual" = "$expected" ]; then
		echo "ok   $desc"
	else
		echo "FAIL $desc"
		echo "  expected: $(echo "$expected" | tr '\n' ' ')"
		echo "  actual:   $(echo "$actual" | tr '\n' ' ')"
		failures=$((failures + 1))
	fi
}

expect_marker() {
	desc=$1
	if [ "$2" = present ] && [ ! -f "$marker" ]; then
		echo "FAIL $desc: marker was deleted"
		failures=$((failures + 1))
	elif [ "$2" = absent ] && [ -f "$marker" ]; then
		echo "FAIL $desc: marker was kept"
		failures=$((failures + 1))
	fi
}

unchanged="<--nice-name=$pkg>
<two words>"
armed="<$agent1>
<$agent2>
<--nice-name=$pkg>
<two words>"

now=$(date +%s)

printf '41234 %s\n' "$now" >"$marker"
expect "armed now adds the agent line" "$(run $pkg)" "$armed"
expect_marker "armed now" absent

printf '41234 %s\n' $((now - 25)) >"$marker"
expect "armed 25 s ago still adds it" "$(run $pkg)" "$armed"
expect_marker "armed 25 s ago" absent

printf '41234 %s\n' "$now" >"$marker"
run $pkg >/dev/null
expect "the second start after one arm is unarmed" "$(run $pkg)" "$unchanged"

printf '41234 %s\n' $((now - 31)) >"$marker"
expect "stale marker is ignored" "$(run $pkg)" "$unchanged"
expect_marker "stale marker" absent

printf '41234 %s\n' $((now + 100)) >"$marker"
expect "future-dated marker is ignored" "$(run $pkg)" "$unchanged"
expect_marker "future-dated marker" absent

for bad in "" "41234" "abc $now" "41234 abc" "0 $now" "70000 $now" "041234 $now" "41234 0$now" "-1 $now" \
	"41234 $now; touch $tmp/pwned" "41234 99999999999999999999"; do
	printf '%s\n' "$bad" >"$marker"
	expect "malformed marker '$bad' is ignored" "$(run $pkg 2>/dev/null)" "$unchanged"
	expect_marker "malformed marker '$bad'" absent
done
[ -e "$tmp/pwned" ] && {
	echo "FAIL marker contents were executed"
	failures=$((failures + 1))
}

printf '41234 %s\n' "$now" >"$marker"
expect "a :service process is not armed" "$(run $pkg:service)" "<--nice-name=$pkg:service>
<two words>"
expect_marker "a :service process" present
rm -f "$marker"

expect "no marker leaves argv unchanged" "$(run $pkg)" "$unchanged"

printf '#!/bin/sh\necho "<COTG_JDWP=${COTG_JDWP:-}>"\n' >"$tmp/env"
chmod +x "$tmp/env"
run_env() {
	"$shell" "$tmp/lib/wrap.sh" "$tmp/env" "--nice-name=$pkg"
}
printf '41234 %s\n' "$now" >"$marker"
expect "an armed start tells the log sender" "$(run_env)" "<COTG_JDWP=1>"
expect "an unarmed start does not" "$(run_env)" "<COTG_JDWP=>"

# An app moved to adopted storage: its code, this script included, and its data dir are on the
# volume, and the internal path is not looked at.
adopted=$tmp/mnt/expand/0123-4567
adopted_data=$adopted/user/$(($(id -u) / 100000))/$pkg
mkdir -p "$adopted/app/$pkg-1/lib/arm64" "$adopted_data"
cp "$tmp/lib/wrap.sh" "$adopted/app/$pkg-1/lib/arm64/wrap.sh"
run_adopted() {
	"$shell" "$adopted/app/$pkg-1/lib/arm64/wrap.sh" "$tmp/cmd" "--nice-name=$pkg" "two words"
}
printf '41234 %s\n' "$now" >"$adopted_data/cotg-jdwp"
printf '41234 %s\n' "$now" >"$marker"
expect "an app on adopted storage is armed by its own marker" "$(run_adopted)" "$armed"
[ -f "$adopted_data/cotg-jdwp" ] && {
	echo "FAIL adopted storage: marker was kept"
	failures=$((failures + 1))
}
expect_marker "adopted storage leaves the internal marker" present
rm -f "$marker"

cp "$tmp/user" "$tmp/lib/libcotg_user_wrap.so"
printf '41234 %s\n' "$now" >"$marker"
expect "the user's script runs with the agent line" "$(run $pkg)" "<user-script>
$armed"
expect "the user's script runs unarmed too" "$(run $pkg)" "<user-script>
$unchanged"

if [ "$failures" -ne 0 ]; then
	echo "$failures failure(s) under $shell"
	exit 1
fi
echo "all passed under $shell"
