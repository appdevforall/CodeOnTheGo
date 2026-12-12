# Runs one plugin command, written by AgentRunner to "$id.cmd" and "$id.dir" beside this script,
# in a bash process of its own, so a cd or export does not reach the next command.
#
# It reports to the Terminal with OSC 133 shell-integration marks, which the terminal does not
# show: "C" where the command's output starts and "D;<exit code>" when it ends, Ctrl-C included.
# Both carry cogo-id=<id>, so a mark the user's own shell prints is never taken for this command,
# and cogo-pid=<pid>, so the Terminal can tell this run still holds the foreground as it exits.

id=$1
dir=${0%/*}

mark() {
	printf '\033]133;%s;cogo-id=%s;cogo-pid=%s\007' "$1" "$id" "$$"
}

# Deletes whatever files of this command are left. By id rather than by name, so a file AgentRunner
# adds later goes too; only for an id like AgentRunner's, so the pattern cannot reach other files;
# and with globbing on, should a BASH_ENV have turned it off.
leftovers() {
	case $id in '' | *[!A-Za-z0-9_-]*) return ;; esac
	local -
	set +f
	set -- "$dir/$id".*
	[ -e "$1" ] || return 0
	rm -f -- "$@"
}

# Set first, so every way out reports an exit code and leaves no files behind, a Ctrl-C before
# the command starts included. INT is ignored while it cleans up, so a second Ctrl-C cannot stop it
# halfway.
trap 'status=$?; trap "" INT; leftovers; mark "D;$status"' EXIT

# Taken by a rename, which AgentRunner.withdraw cannot race: either this run or the Terminal gets it.
mv -- "$dir/$id.cmd" "$dir/$id.run" 2>/dev/null || exit 1
cmd=$(cat "$dir/$id.run") || exit 1
wd=$(cat "$dir/$id.dir") || exit 1
# Gone before the command starts: a long run that is force-stopped would otherwise leave them.
leftovers

mark C
printf '$ %s\n' "$cmd"
cd -- "${wd:-$HOME}" || exit 1
# In a subshell, so an exec or a trap in the command cannot take the EXIT trap with it.
(eval "$cmd")
