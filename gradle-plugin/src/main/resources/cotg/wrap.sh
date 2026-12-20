#!/system/bin/sh
# Added by Code on the Go to Debug builds (ADFA-7162). Starts the app with a JDWP agent that
# connects to CoGo's debugger, but only when CoGo armed this start less than 30 s ago.
# The marker ("<port> <epochSeconds>\n") and the 30 s window are the target runtime's JdwpMarker;
# keep the two in step.
# POSIX sh for mksh and toybox: no arrays, no heredocs, no external tools but id and date.
cmd=$1
shift

name=
for arg in "$@"; do
	case $arg in
	--nice-name=*) name=${arg#--nice-name=} ;;
	esac
done

# Only the main process is armed. A ":service" process leaves the marker to the main one.
case $name in
'' | *:*) ;;
*)
	# The runtime writes the marker in ApplicationInfo.dataDir: /data/user/<userId>/<package>, or
	# /mnt/expand/<uuid>/user/<userId>/<package> for an app on adopted storage, where its code
	# (and this script, $0) lives too. The user id covers work profiles and secondary users. The
	# package is the process name up to any ":", so the test of the ":" rule sees a marker it
	# could take.
	case $0 in
	/mnt/expand/*/*)
		volume=${0#/mnt/expand/}
		users=/mnt/expand/${volume%%/*}/user/
		;;
	*) users=/data/user/ ;;
	esac
	marker=$users$(($(id -u) / 100000))/${name%%:*}/cotg-jdwp
	if [ -f "$marker" ]; then
		port=
		epoch=
		read -r port epoch <"$marker"
		# Always deleted, so a stray marker can arm at most one start.
		rm -f "$marker"
		armed=1
		# Digits only, no leading zero (octal in some shells), short enough for 32-bit mksh.
		for n in "$port" "$epoch"; do
			case $n in
			'' | *[!0-9]* | 0* | ???????????*) armed= ;;
			esac
		done
		if [ -n "$armed" ] && [ "$port" -le 65535 ]; then
			age=$(($(date +%s) - epoch))
			if [ "$age" -ge 0 ] && [ "$age" -lt 30 ]; then
				# The log sender reads this: a paused main thread cannot start a foreground service.
				export COTG_JDWP=1
				set -- -Xplugin:libopenjdkjvmti.so -agentpath:libjdwp.so=transport=dt_socket,server=n,suspend=y,address=127.0.0.1:$port "$@"
			fi
		fi
	fi
	;;
esac

# The project's own lib/<abi>/wrap.sh, renamed by the build so it still runs after this one.
user=${0%/*}/libcotg_user_wrap.so
if [ -f "$user" ]; then
	exec "$user" "$cmd" "$@"
fi
exec "$cmd" "$@"
