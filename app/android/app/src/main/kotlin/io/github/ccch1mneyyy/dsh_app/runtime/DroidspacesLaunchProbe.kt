package io.github.ccch1mneyyy.dsh_app.runtime

/** Only a successful named run in the same network namespace can skip fleet discovery.
 * The settings probe always requests the full list. Never reuse UID or mount checks from a prior run. */
internal object DroidspacesLaunchProbe {
    const val DIRECT = "__DS_NAMED_HOST_OK__"

    fun script(binary: String, run: String, launch: Boolean): String {
        val bin = DroidspacesRuntime.shellQuote(binary)
        val prelude = $$$"""
            HOST_NETNS=$(readlink /proc/1/ns/net 2>/dev/null || readlink /proc/self/ns/net 2>/dev/null || true)
            echo "__DS_HOST_NETNS__=$HOST_NETNS"
            if [ ! -x $$$bin ]; then echo __DS_NO_BIN__; exit 0; fi
        """.trimIndent()
        val list = $$$"""
            SHOW_OUT=$($$$bin show --json 2>&1); SHOW_RC=$?
            echo __DS_SHOW_BEGIN__; printf '%s\n' "$SHOW_OUT"; echo __DS_SHOW_END__
            if [ "$SHOW_RC" -ne 0 ]; then exit "$SHOW_RC"; fi
        """.trimIndent()
        if (!launch) return "$prelude\n$list\necho __DS_PROBE_BEGIN__\n$run 2>&1 || echo __DS_PROBE_ERR__=\$?"

        // NAT and missing namespaces still need show --json for the container address.
        // Keep the first result so the guest probe never runs twice on that path.
        return prelude + "\nRESULT=\$($run 2>&1); RC=\$?\n" + $$$"""
            named=no
            if [ "$RC" = 0 ] && [ -n "$HOST_NETNS" ]; then
              while IFS= read -r line; do
                if [ "$line" = "GUEST_NETNS=$HOST_NETNS" ]; then named=yes; break; fi
              done <<DS_RESULT
            $RESULT
            DS_RESULT
            fi
            if [ "$named" = yes ]; then
              echo $$$DIRECT
            else
              __DISCOVER__
            fi
            echo __DS_PROBE_BEGIN__
            printf '%s\n' "$RESULT"
            if [ "$RC" != 0 ]; then echo "__DS_PROBE_ERR__=$RC"; fi
        """.trimIndent().replace("__DISCOVER__", list)
    }
}
