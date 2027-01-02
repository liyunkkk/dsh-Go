package io.github.ccch1mneyyy.dsh_app.runtime

/** The container is the durable state. Never unlink a running or rollback release to install another. */
internal object EngineReleases {
    private val prelude = $$$"""
        set -eu
        BASE='$$${DroidspacesRuntime.RUNTIME_ROOT}'
        mkdir -p "$BASE/releases"
        cd "$BASE"
        exec 9>.release-lock
        flock -n 9 || exit 18
        valid() {
          case "$1" in releases/*) ;; *) return 1;; esac
          case "${1#releases/}" in ''|.*|*[!a-zA-Z0-9_.-]*) return 1;; esac
          [ ! -L "$1" ] && [ -x "$1/bin/dsh" ] && [ -x "$1/opt/node/bin/node" ]
        }
        link() {
          ln -s "$1" "$BASE/.switch-$$"
          mv -Tf "$BASE/.switch-$$" "$BASE/$2"
        }
        old=$(readlink current || true)
        prev=$(readlink previous || true)
    """.trimIndent() + "\n"

    fun install(fallback: String, flag: String, source: String, required: String? = null): String {
        require(flag in setOf("-xJf", "-xzf", "-xf"))
        val input = if (source == "-") "-" else DroidspacesRuntime.shellQuote(source)
        val check = if (source == "-") "" else "[ -f $input ] || { echo 'engine archive not found' >&2; exit 10; }\n"
        return prelude + check + $$$"""
            STAGE=$(mktemp -d "$BASE/.stage-import-XXXXXXXX")
            trap 'rm -rf -- "$STAGE"; rm -f "$BASE/.switch-$$"' EXIT
            tar $$$flag $$$input -C "$STAGE" --no-same-owner
            [ -x "$STAGE/opt/node/bin/node" ] || exit 11
            [ -x "$STAGE/bin/dsh" ] || exit 12
            [ -s "$STAGE/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js" ] || exit 13
            [ -s "$STAGE/etc/dsh-app/dsh-web.droidspaces.patch.yml" ] || exit 13
            [ ! -L "$STAGE/.dsh-go-version" ] || exit 14
            ver=$(head -n 1 "$STAGE/.dsh-go-version" 2>/dev/null || true)
            required=$$${DroidspacesRuntime.shellQuote(required.orEmpty())}
            [ -z "$required" ] || [ "$ver" = "$required" ] || exit 14
            if [ -z "$ver" ]; then
              ver=$$${DroidspacesRuntime.shellQuote(fallback)}
              printf '%s\n' "$ver" > "$STAGE/.dsh-go-version"
            fi
            case "$ver" in ''|.*|*[!a-zA-Z0-9_.-]*) exit 14;; esac
            [ "${#ver}" -lt 180 ] || exit 14
            # Keep the package's release identity even on a same-version reinstall.
            rel="releases/$ver-${STAGE##*-}"
            chmod 755 "$STAGE"
            if valid "$old"; then
              ln -s "../${old#releases/}" "$STAGE/.pending-previous"
            fi
            mv -T "$STAGE" "$rel"
            if valid "$old"; then link "$old" previous; fi
            link "$rel" current
        """.trimIndent()
    }

    // A late callback from an earlier launch cannot confirm or revert another release.
    fun switchBack(pending: String?): String = prelude + $$$"""
        expected=$$${DroidspacesRuntime.shellQuote(pending.orEmpty())}
        [ -z "$expected" ] || { [ "$old" = "$expected" ] && [ -L current/.pending-previous ]; } || exit 16
        valid "$prev" && [ "$prev" != "$old" ] || exit 17
        if [ -n "$expected" ]; then
          [ "$(readlink current/.pending-previous)" = "../${prev#releases/}" ] || exit 16
        fi
        link "$prev" current
        if valid "$old"; then
          rm -f -- "$old/.pending-previous"
          link "$old" previous
        fi
    """.trimIndent()

    fun confirm(pending: String): String = prelude + $$$"""
        [ "$old" = $$${DroidspacesRuntime.shellQuote(pending)} ] && valid "$old" || exit 16
        rm -f -- "$old/.pending-previous"
    """.trimIndent()
}
