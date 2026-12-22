package dev.incusspawn.proxy;

import io.hyperfoil.tools.jjq.value.JqObject;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.AntigravitySetup;
import dev.incusspawn.tool.ClaudeSetup;
import dev.incusspawn.tool.CodexSetup;
import dev.incusspawn.tool.McpClients;
import dev.incusspawn.tool.McpStdioBridge;
import dev.incusspawn.tool.ToolDef;

import java.util.List;

/**
 * Registers {@code isx mcp} in the agents of an instance branched with {@code --mcp-client},
 * Claude Code (#1182), Codex, Pi, opencode and Antigravity CLI (#2476), and takes it out of every other.
 *
 * <p>Reconciled from the {@link Metadata#MCP_CALLER} stamp on every isx start, by the exec that
 * already delivers the per-start secret ({@link InstanceSecret#GUEST_SCRIPT}): the host says
 * whether the instance holds the grant ({@link #ENV}), and a marker per agent in the rootfs says
 * whether isx registered the server there before. Only on a mismatch does the script change the
 * agent's config: for Claude Code a bash edit of {@code ~/.claude.json} ({@link #CLAUDE_EDIT}),
 * with {@code claude mcp add-json} or {@code claude mcp remove} at user scope only when the file
 * is not laid out as expected, {@code codex mcp add}, {@code pi mcp add} or {@code pi mcp remove},
 * and for opencode and Antigravity CLI a Node edit of their config ({@link #configEdit}), so a
 * steady-state start costs a few file tests
 * per agent and runs nothing as the agent, whichever agents the template has. A copy of a
 * coordinator carries the registrations and markers until its first isx start, which removes
 * them: no copy carries the stamp.
 *
 * <p>The registration is not the capability. The proxy decides who reaches the server by
 * address, per-start secret and stamp, so a registration left behind, or one a user adds by
 * hand, reaches nothing an instance without the stamp could not.
 *
 * <p>Root runs the script, and the agent can put its own {@code claude}, {@code codex}, {@code pi},
 * {@code node}, {@code bash} or {@code sh} (the shell of Codex's timeout edit, {@link #CODEX_TOOL_TIMEOUT_SCRIPT})
 * first on the PATH they are run from ({@code claude} lives in its home anyway): each only ever
 * runs as the agent, never as root. The marker is root's, so nothing in the guest but this script
 * decides what isx believes it registered.
 */
public final class McpClientRegistration {

    /** The name the server is registered under in Claude Code, in an instance as on the host. */
    public static final String SERVER_NAME = "isx";
    /** The exec environment variable that says the instance holds the grant: {@code 1}, and nothing else, does. */
    public static final String ENV = "ISX_MCP_CLIENT";
    /**
     * The name the workshop's server is registered under in an {@code isx workshop} instance's
     * agents (#3339): not {@link #SERVER_NAME}, which is the coordinator's, so neither
     * reconcile ever takes out the other's entry.
     */
    public static final String WORKSHOP_SERVER_NAME = dev.incusspawn.tool.McpServer.RESERVED_WORKSHOP_NAME;
    /** The exec environment variable that says the instance holds a workshop session: {@code 1}, and nothing else, does. */
    public static final String WORKSHOP_ENV = "ISX_WORKSHOP";
    private static final String MARKER_DIR = "/var/lib/isx";
    /** Root's record that isx registered the server in this rootfs's Claude Code: {@link #ENTRY_VERSION}, of the entry it registered. */
    static final String MARKER = MARKER_DIR + "/mcp-client-registered";
    private static final String CODEX_MARKER = MARKER_DIR + "/mcp-client-registered-codex";
    /** The same record for Pi: {@link #PI_ENTRY_VERSION}. */
    static final String PI_MARKER = MARKER_DIR + "/mcp-client-registered-pi";
    /** The same record for opencode: {@link #OPENCODE_ENTRY_VERSION}. */
    static final String OPENCODE_MARKER = MARKER_DIR + "/mcp-client-registered-opencode";
    /** The same record for Antigravity CLI: {@link #ANTIGRAVITY_ENTRY_VERSION}. */
    static final String ANTIGRAVITY_MARKER = MARKER_DIR + "/mcp-client-registered-antigravity";
    private static final String AGENT_HOME = "/home/agentuser";
    /** Claude Code's user-scope config, where the entry lives. */
    static final String CLAUDE_CONFIG = ClaudeSetup.CLAUDE_JSON_PATH;
    /** Pi's user-level MCP config, where its entry lives. */
    static final String PI_CONFIG = dev.incusspawn.tool.PiSetup.MCP_CONFIG_PATH;
    /** opencode's global config, which {@code OpencodeSetup} writes and its {@code mcp} section is in. */
    static final String OPENCODE_CONFIG = AGENT_HOME + "/.config/opencode/opencode.json";
    /** Antigravity CLI's MCP config, which {@code mcpServers} is in. */
    static final String ANTIGRAVITY_CONFIG = AntigravitySetup.MCP_CONFIG_PATH;
    /** How long root may spend reading an agent's config, and how much of it. */
    static final int CONFIG_READ_SECONDS = 2;
    static final int CONFIG_READ_BYTES = 16 << 20;

    /**
     * What Claude Code runs before each request for the headers to send: the secret, read by its
     * absolute path, so it also works for a {@code claude -p} under a systemd unit that never
     * read the login profile naming it ({@link InstanceSecret#FILE_ENV_VAR}).
     */
    static final String HEADERS_HELPER = "printf '{\"" + InstanceSecret.HEADER + "\":\"%s\"}' \"$(cat "
            + InstanceSecret.GUEST_PATH + ")\"";

    /**
     * One server isx registers in an instance's agents, and the exec variable that says whether
     * this start's instance should have it: the coordinator's {@code isx mcp} ({@link #COORDINATOR})
     * or the workshop's ({@link #WORKSHOP}, #3339). Each has its own name, endpoint and markers, so
     * reconciling one never touches the other's entry.
     *
     * @param name        the name the agents know it by
     * @param path        its path at {@link ProxyConfig#MCP_DOMAIN}
     * @param env         the exec variable whose {@code 1}, and nothing else, says the instance holds it
     * @param shellVar    the script's own copy of {@code env}, unset with it
     * @param markerStem  the stem of root's markers, one per agent
     * @param description how Pi describes it to the model
     */
    record Server(String name, String path, String env, String shellVar, String markerStem, String description) {

        String url() {
            return "https://" + ProxyConfig.MCP_DOMAIN + path;
        }

        /** The entry, as {@code claude mcp add-json} takes it. */
        String serverJson() {
            return JqObject.builder(3)
                    .put("type", "http")
                    .put("url", url())
                    .put("headersHelper", HEADERS_HELPER)
                    .build().toJsonString();
        }

        /** A digest of {@link #serverJson}, which Claude Code's marker records. */
        String entryVersion() {
            return ToolDef.sha256hex("user " + name + " " + serverJson()).substring(0, 16);
        }

        /** Root's file test and bounded read of {@code config} for this server's endpoint. */
        String configHasEntry(String config) {
            return McpClientRegistration.configHasEntry(config, "grep -qF '" + ProxyConfig.MCP_DOMAIN + path + "\"'");
        }

        String marker(String agent) {
            return MARKER_DIR + "/" + markerStem + (agent.isEmpty() ? "" : "-" + agent);
        }

        // A custom server may use the same endpoint. Check the table written by codex mcp add, and the timeout added to it,
        // with sed and grep alone: the base image has no awk (#3396)
        String codexConfigHasEntry() {
            return McpClientRegistration.configHasEntry(CodexSetup.CONFIG_PATH,
                    "{ t=$(sed -n '" + McpClients.codexTableAddress(name) + ",/^\\[/p' | grep -v '^\\['); "
                    + "printf '%s\\n' \"$t\" | grep -qF '" + url() + "\"' "
                    + "&& printf '%s\\n' \"$t\" | grep -q '" + McpClients.CODEX_TIMEOUT_KEY + "'; }");
        }

        /** Codex's timeout edit for it ({@link McpClients#codexToolTimeoutScript}). */
        String codexToolTimeoutScript() {
            return McpClients.codexToolTimeoutScript(name, CALL_TIMEOUT_SECONDS);
        }

        /** The add, then the timeout it cannot set: one step, so a failed edit leaves the marker for the next start. */
        String codexAddWithTimeout() {
            return "codex mcp add " + name + " -- node --use-openssl-ca "
                    + McpStdioBridge.PATH + " --url " + url() + " --header " + InstanceSecret.HEADER
                    + " --header-file " + InstanceSecret.GUEST_PATH
                    + " && isx_as_agent sh -c " + Container.shellQuote(codexToolTimeoutScript());
        }

        String codexEntryVersion() {
            return ToolDef.sha256hex(codexAddWithTimeout()).substring(0, 16);
        }

        /**
         * The arguments {@code pi mcp add} takes for the entry, after the server's name. Its tools
         * are {@code direct}: declared to the model like Claude Code's, rather than Pi's default of
         * reaching them only from codemode scripts, since each set is small and is the agent's
         * main job in its instance.
         */
        List<String> piAddArgs() {
            return List.of(
                    "--url", url(),
                    "--header", InstanceSecret.HEADER + "=" + PI_HEADER_VALUE,
                    "--exposure", "direct",
                    "--description", description);
        }

        String piEntryVersion() {
            return ToolDef.sha256hex("pi " + name + " " + String.join(" ", piAddArgs())).substring(0, 16);
        }

        /**
         * opencode's entry: a remote server whose header opencode reads from the secret's file when it
         * loads its config, once per process ({@code {file:...}}), so an opencode started before a
         * rotation keeps the old secret; every rotation is a start of a stopped instance, which no
         * process outlives. A missing file fails opencode's config, and with it opencode, until isx
         * delivers the secret again, which every way into the instance through isx does first.
         * {@code oauth: false}, so a refusal is reported as one, never answered with an OAuth flow.
         */
        String opencodeServerJson() {
            return JqObject.builder(4)
                    .put("type", "remote")
                    .put("url", url())
                    .put("headers", JqObject.builder(1).put(InstanceSecret.HEADER, "{file:" + InstanceSecret.GUEST_PATH + "}").build())
                    .put("oauth", false)
                    .build().toJsonString();
        }

        String opencodeEntryVersion() {
            return ToolDef.sha256hex("opencode " + name + " " + opencodeServerJson()).substring(0, 16);
        }

        /**
         * Antigravity CLI's entry: it reads no variable, file or helper in its config, so the server is
         * {@link McpStdioBridge}, a stdio server that reads the secret's file for each request. Nothing
         * secret is in the entry. Registered only where the bridge is installed (a build of this
         * version); an older image tries again after it is rebuilt. {@code timeoutSeconds} replaces
         * agy's own limit of three minutes for one call ({@link #CALL_TIMEOUT_SECONDS}).
         */
        String antigravityServerJson() {
            return JqObject.builder(3)
                    .put("command", "node")
                    .put("args", io.hyperfoil.tools.jjq.value.JqArray.arrayBuilder()
                            .add(McpStdioBridge.PATH).add("--url").add(url())
                            .add("--header").add(InstanceSecret.HEADER)
                            .add("--header-file").add(InstanceSecret.GUEST_PATH).build())
                    .put("timeoutSeconds", (long) CALL_TIMEOUT_SECONDS)
                    .build().toJsonString();
        }

        String antigravityEntryVersion() {
            return ToolDef.sha256hex("antigravity " + name + " " + antigravityServerJson()).substring(0, 16);
        }
    }

    /** The coordinator's {@code isx mcp}, for an instance holding {@link Metadata#MCP_CALLER} (#1182). */
    static final Server COORDINATOR = new Server(SERVER_NAME, "/mcp", ENV, "isx_mcp", "mcp-client-registered",
            "isx: create, run and delegate to disposable isx instances");

    /**
     * The workshop's server, for an instance holding {@link Metadata#WORKSHOP_SESSION} (#3339): its
     * own name, so the coordinator's {@code isx} entry, which a workshop instance never holds, and
     * this one are reconciled apart.
     */
    static final Server WORKSHOP = new Server(WORKSHOP_SERVER_NAME, "/workshop", WORKSHOP_ENV, "isx_ws",
            "mcp-workshop-registered", "isx workshop: read isx's docs and definitions, and stage template proposals for review");

    /** The coordinator's entry, as {@code claude mcp add-json} takes it. */
    static final String SERVER_JSON = COORDINATOR.serverJson();

    /**
     * What the marker records: a digest of {@link #SERVER_JSON}, so a coordinator registered by
     * an isx whose entry differed (another URL or headers helper) is registered again on its next
     * start, at no cost to a start that finds it current.
     */
    static final String ENTRY_VERSION = COORDINATOR.entryVersion();

    /**
     * Checks the agent's config for the coordinator's endpoint. Reading the file lets start detect
     * a removed entry without launching an MCP client or connecting to the server.
     *
     * <p>The file is the agent's, read by root in an exec whose limit,
     * {@link dev.incusspawn.incus.IncusClient#READY_SCRIPT_LIMIT}, is far longer, so the
     * read is bounded in both time and size: the agent may put a FIFO there (after the regular
     * file test as easily as before it), a link to a device, or a sparse file of any size. A
     * read cut short answers "no entry", which costs a re-registration, never a hang.
     */
    static String configHasEntry(String config) {
        return COORDINATOR.configHasEntry(config);
    }

    private static String configHasEntry(String config, String filter) {
        return "{ [ -f " + config + " ] && timeout -k 1 " + CONFIG_READ_SECONDS + " head -c "
                + CONFIG_READ_BYTES + " " + config + " 2>/dev/null | " + filter + "; }";
    }

    /**
     * How long Codex and Antigravity CLI wait for one call to the server, in seconds: a day. Each
     * ends an MCP call at a default deadline of its own, so a foreground {@code exec}, which has no
     * limit, would be killed when the agent cancelled it (design/mcp.md "MCP server: delegating work
     * to isx instances"). A day covers long commands; a hung call is still ended by cancelling it.
     * Set explicitly, it also stops depending on the agent's default.
     */
    public static final int CALL_TIMEOUT_SECONDS = 86400;

    /** Codex's timeout edit for the coordinator ({@link McpClients#codexToolTimeoutScript}), on the host as in an instance. */
    public static final String CODEX_TOOL_TIMEOUT_SCRIPT = McpClients.codexToolTimeoutScript(SERVER_NAME, CALL_TIMEOUT_SECONDS);

    /** The same per-config checks used by start, combined for the branch diagnostic. */
    static final String ANY_CONFIG_HAS_ENTRY = "{ " + String.join(" || ",
            configHasEntry(CLAUDE_CONFIG), COORDINATOR.codexConfigHasEntry(), configHasEntry(PI_CONFIG),
            configHasEntry(OPENCODE_CONFIG), configHasEntry(ANTIGRAVITY_CONFIG)) + "; }";

    /**
     * The value of Pi's header: Pi runs a value that starts with {@code !} as a command, per
     * connection, so it sends the current secret, read by its path as {@link #HEADERS_HELPER} is.
     */
    static final String PI_HEADER_VALUE = "!cat " + InstanceSecret.GUEST_PATH;

    /** The arguments {@code pi mcp add} takes for the coordinator's entry, after the server's name. */
    static final List<String> PI_ADD_ARGS = COORDINATOR.piAddArgs();

    /** {@link #ENTRY_VERSION} for Pi's entry. */
    static final String PI_ENTRY_VERSION = COORDINATOR.piEntryVersion();

    /** opencode's entry for the coordinator ({@link Server#opencodeServerJson}). */
    static final String OPENCODE_SERVER_JSON = COORDINATOR.opencodeServerJson();

    /** {@link #ENTRY_VERSION} for opencode's entry. */
    static final String OPENCODE_ENTRY_VERSION = COORDINATOR.opencodeEntryVersion();

    /** Antigravity CLI's entry for the coordinator ({@link Server#antigravityServerJson}). */
    static final String ANTIGRAVITY_SERVER_JSON = COORDINATOR.antigravityServerJson();

    /** {@link #ENTRY_VERSION} for Antigravity CLI's entry. */
    static final String ANTIGRAVITY_ENTRY_VERSION = COORDINATOR.antigravityEntryVersion();

    /**
     * Node, run as the agent, that sets ({@code add}) or deletes ({@code remove}) the server's
     * entry under {@code key} in the agent's JSON config at {@code config}: opencode has no command
     * that removes one, its {@code mcp add} cannot set {@code oauth}, and Antigravity CLI's config
     * is a file only. It reads the file as JSON, which is what the agent's setup writes; a file it
     * cannot parse (a person's comments) is left as it is, and the failure leaves the marker too,
     * so the next start tries again. It replaces the file by a rename, keeping its mode; a link (a
     * dotfiles resource) is followed, so the rename replaces its target, never the link. A file
     * that is missing is made by an {@code add}.
     */
    static String configEdit(String config, String key, String serverJson) {
        return configEdit(config, key, SERVER_NAME, serverJson);
    }

    /** {@link #configEdit(String, String, String)} for the server named {@code name}. */
    static String configEdit(String config, String key, String name, String serverJson) {
        var entry = "m['" + name + "']";
        return "const fs=require('fs'),path=require('path');"
                + "let f='" + config + "';try{f=fs.realpathSync(f)}catch(e){}"
                + "const add=process.argv[1]==='add';let c={},mode=0o644;"
                + "try{mode=fs.statSync(f).mode&0o777;c=JSON.parse(fs.readFileSync(f,'utf8'))}"
                + "catch(e){if(e.code!=='ENOENT')process.exit(1);if(!add)process.exit(0)}"
                + "if(!c||typeof c!=='object'||Array.isArray(c))process.exit(1);"
                + "const m=c." + key + "&&typeof c." + key + "==='object'&&!Array.isArray(c." + key + ")?c." + key + ":{};"
                + "if(add)" + entry + "=" + serverJson + ";"
                + "else if(!" + entry + ")process.exit(0);"
                + "else delete " + entry + ";"
                + "c." + key + "=m;fs.mkdirSync(path.dirname(f),{recursive:true});"
                + "const t=f+'.isx-'+process.pid;fs.writeFileSync(t,JSON.stringify(c,null,2)+'\\n',{mode});fs.renameSync(t,f)";
    }

    /**
     * Bash, run as the agent with {@code add} or {@code remove} as its first argument, that sets
     * or deletes the server's entry in the {@code mcpServers} object of Claude Code's
     * {@code ~/.claude.json}, keeping every other key (#3380), so a coordinator's start does not
     * start Claude Code twice to do it. The guest may have nothing that reads JSON, or even awk
     * (the Fedora base image has neither, and {@code claude} is a native binary), so it edits
     * lines with bash's own builtins (3.2's, which macOS's test runs have). That is sound only
     * for the layout both Claude Code and the build ({@code ClaudeSetup}) write: one key per
     * line, two spaces per level, top-level keys at two and their entries at four.
     * {@code ClaudeSetup}'s login script may have replaced the last {@code }} with its
     * {@code customApiKeyResponses} line, which is kept as it is. A link is followed, so the
     * rename replaces its target, and the copy keeps the file's mode. It holds the lock Claude
     * Code takes for its own saves, the directory {@code ~/.claude.json.lock}, beside the path and
     * never beside a link's target, as Claude Code's is. Claude Code reads the file again under
     * it before it writes, so a running Claude Code keeps the edit; a lock held for two seconds
     * is left to Claude Code's own commands. Any other
     * layout exits 1 with the file as it was, and the caller falls back to Claude Code's own
     * commands; nothing to change exits 0 and writes nothing.
     */
    static final String CLAUDE_EDIT = claudeEditScript(SERVER_NAME, SERVER_JSON);

    /** {@link #CLAUDE_EDIT} for the server named {@code name}, whose entry is {@code serverJson}. */
    static String claudeEditScript(String name, String serverJson) {
        return """
            op=$1
            f=@CONFIG@
            k=$f.lock i=0
            if [ -e "$f" ] || [ -L "$f" ]; then f=$(readlink -f "$f") || exit 1; fi
            until mkdir "$k" 2>/dev/null; do i=$((i + 1)); [ "$i" -lt 20 ] && sleep 0.1 || exit 1; done
            trap 'rmdir "$k"' EXIT
            if [ ! -e "$f" ]; then [ "$op" = add ] || exit 0; printf '{}\n' > "$f" || exit 1; fi
            [ -f "$f" ] || exit 1
            l=(); while IFS= read -r x || [ -n "$x" ]; do l+=("$x"); done < "$f" || exit 1
            e='    "@NAME@": '@ENTRY@
            n=${#l[@]}
            if [ "$n" = 1 ] && [ "${l[0]}" = '{}' ]; then
              [ "$op" = add ] || exit 0
              o=('{' '  "mcpServers": {' "$e" '  }' '}')
            else
              [ "$n" -ge 3 ] && [ "${l[0]}" = '{' ] || exit 1
              case ${l[1]} in '  "'*) ;; *) exit 1 ;; esac
              case ${l[n-1]} in '}'|',"customApiKeyResponses":{'*'}}') ;; *) exit 1 ;; esac
              s=-1
              for ((i = 1; i < n - 1; i++)); do case ${l[i]} in '  "mcpServers":'*) s=$i; break ;; esac; done
              if [ "$s" -lt 0 ]; then
                [ "$op" = add ] || exit 0
                o=("${l[0]}" '  "mcpServers": {' "$e" '  },' "${l[@]:1}")
              elif [ "${l[s]}" = '  "mcpServers": {}' ] || [ "${l[s]}" = '  "mcpServers": {},' ]; then
                [ "$op" = add ] || exit 0
                c=; case ${l[s]} in *,) c=, ;; esac
                o=("${l[@]:0:s}" '  "mcpServers": {' "$e" "  }$c" "${l[@]:s+1}")
              else
                [ "${l[s]}" = '  "mcpServers": {' ] || exit 1
                for ((z = s + 1; z < n - 1; z++)); do case ${l[z]} in '  }'*) break ;; esac; done
                [ "$z" -lt $((n - 1)) ] || exit 1
                case ${l[z]} in '  }'|'  },') ;; *) exit 1 ;; esac
                a=-1
                for ((i = s + 1; i < z; i++)); do case ${l[i]} in '    "@NAME@": '*) a=$i; break ;; esac; done
                rest=$((z - s - 1))
                if [ "$a" -ge 0 ]; then
                  b=$a
                  case ${l[a]} in
                    *'{'|*'[')
                      for ((b = a + 1; b < z; b++)); do case ${l[b]} in '    }'*|'    ]'*) break ;; esac; done
                      [ "$b" -lt "$z" ] || exit 1 ;;
                  esac
                  case ${l[b]} in *,) ;; *) if [ "$a" -gt $((s + 1)) ]; then l[a-1]=${l[a-1]%,}; fi ;; esac
                  rest=$((rest - (b - a + 1)))
                  l=("${l[@]:0:a}" "${l[@]:b+1}")
                elif [ "$op" != add ]; then
                  exit 0
                fi
                if [ "$op" = add ]; then
                  if [ "$rest" -gt 0 ]; then e="$e,"; fi
                  o=("${l[@]:0:s+1}" "$e" "${l[@]:s+1}")
                else
                  o=("${l[@]}")
                fi
              fi
            fi
            t="$f.isx-$$"
            cp -p "$f" "$t" && printf '%s\n' "${o[@]}" > "$t" && mv -f "$t" "$f" && exit 0
            rm -f "$t"
            exit 1
            """.replace("@CONFIG@", CLAUDE_CONFIG).replace("@NAME@", name)
            .replace("@ENTRY@", Container.shellQuote(serverJson));
    }

    /** {@link #claudeEditScript} for {@code op}, falling back to Claude Code's own commands when it was not made. */
    private static String claudeEdit(Server server, String op, String fallback) {
        return "bash -c " + Container.shellQuote(claudeEditScript(server.name(), server.serverJson())) + " bash " + op + " || " + fallback;
    }

    /** {@link #configEdit} for opencode's {@code mcp} object. */
    static final String OPENCODE_EDIT = configEdit(OPENCODE_CONFIG, "mcp", OPENCODE_SERVER_JSON);

    /** {@link #configEdit} for Antigravity CLI's {@code mcpServers} object. */
    static final String ANTIGRAVITY_EDIT = configEdit(ANTIGRAVITY_CONFIG, "mcpServers", ANTIGRAVITY_SERVER_JSON);

    /** The PATH the agent's commands run with, the agent's own directory first. */
    private static final List<String> AGENT_PATH = List.of(AGENT_HOME + "/.local/bin", "/usr/local/bin", "/usr/bin", "/bin");

    /**
     * Shell defining {@code isx_as_agent}: runs its arguments as the agent, never as root, since
     * the agent can replace anything in its home, {@code claude} included. A clean environment,
     * no stdin, and a bound on how long it may take: killed a second after its {@code SIGTERM} when
     * it ignores that, so the delivery's limit can count on the bound.
     */
    static final String AS_AGENT = "isx_as_agent() { (cd " + AGENT_HOME + " && timeout -k 1 10 runuser -u agentuser -- env -i HOME="
            + AGENT_HOME + " PATH=" + String.join(":", AGENT_PATH) + " DISABLE_AUTOUPDATER=1 \"$@\")"
            + " </dev/null; }; ";

    /**
     * Shell test that {@code binary} is on {@link #AGENT_PATH}: root's own file tests, so an
     * instance without the agent spends no process on asking, on any start. Each only stats the
     * path, never opens it, so nothing the agent puts there can make root block. A binary that
     * root sees as executable and the agent cannot run fails its command, which leaves the marker
     * as it was, as any failure does.
     */
    static String onAgentPath(String binary) {
        return "{ " + String.join(" || ", AGENT_PATH.stream().map(d -> "[ -x " + d + "/" + binary + " ]").toList()) + "; }";
    }

    private McpClientRegistration() {}

    /**
     * Shell, run as root after the secret is in place, that brings each agent's registration of
     * each server in line with its variable: {@link #ENV} for the coordinator's, {@link #WORKSHOP_ENV}
     * for the workshop's. Idempotent, since it rides in scripts retried until they answer, and
     * best-effort like the delivery: an instance whose agent is missing or fails keeps that
     * agent's marker as it was, so the next start tries again, and the start goes on. A copy gets
     * one removal attempt per agent: its marker goes with it whatever the removal answered, so an
     * entry it could not remove (one by another name or scope, a removal that timed out) costs
     * no start after the first. Such a leftover entry reaches nothing: the copy has no stamp,
     * and the proxy refuses it.
     */
    static final String GUEST_SCRIPT = COORDINATOR.shellVar() + "=$" + ENV + "; " + WORKSHOP.shellVar() + "=$" + WORKSHOP_ENV
            + "; unset " + ENV + " " + WORKSHOP_ENV + "; { " + AS_AGENT
            + reconcileAll(COORDINATOR, MARKER, CODEX_MARKER, PI_MARKER, OPENCODE_MARKER, ANTIGRAVITY_MARKER)
            + reconcileAll(WORKSHOP, WORKSHOP.marker(""), WORKSHOP.marker("codex"), WORKSHOP.marker("pi"),
                    WORKSHOP.marker("opencode"), WORKSHOP.marker("antigravity"))
            + "} >/dev/null 2>&1; unset " + COORDINATOR.shellVar() + " " + WORKSHOP.shellVar() + " isx_have; true";

    /** The reconcile of {@code server} in each agent, with root's marker for each. */
    private static String reconcileAll(Server server, String claudeMarker, String codexMarker, String piMarker,
                                       String opencodeMarker, String antigravityMarker) {
        var claudeRemove = "claude mcp remove --scope user " + server.name();
        var opencodeEdit = configEdit(OPENCODE_CONFIG, "mcp", server.name(), server.opencodeServerJson());
        var antigravityEdit = configEdit(ANTIGRAVITY_CONFIG, "mcpServers", server.name(), server.antigravityServerJson());
        // An edit of its config, else its own commands, removing first: add-json refuses a name already there
        return reconcile(server, onAgentPath("claude"), claudeMarker, server.entryVersion(), server.configHasEntry(CLAUDE_CONFIG),
                    claudeEdit(server, "remove", "isx_as_agent " + claudeRemove),
                    claudeEdit(server, "add", "{ isx_as_agent " + claudeRemove + "; isx_as_agent claude mcp add-json --scope user "
                            + server.name() + " " + Container.shellQuote(server.serverJson()) + "; }"))
            + reconcile(server, onAgentPath("codex") + " && " + onAgentPath("node") + " && [ -f " + McpStdioBridge.PATH + " ]",
                    codexMarker, server.codexEntryVersion(), server.codexConfigHasEntry(),
                    "codex mcp remove " + server.name(), server.codexAddWithTimeout())
            // pi mcp add replaces an entry of the same name, so only a copy removes it
            + reconcile(server, onAgentPath("pi"), piMarker, server.piEntryVersion(), server.configHasEntry(PI_CONFIG),
                    "pi mcp remove " + server.name(),
                    "pi mcp add " + server.name() + " "
                            + String.join(" ", server.piAddArgs().stream().map(Container::shellQuote).toList()))
            // Set in place, so it is never removed first either; the edit is Node's, which opencode's own
            // binary does not need, so an instance without it is left to try again rather than run a missing command
            + reconcile(server, onAgentPath("opencode") + " && " + onAgentPath("node"), opencodeMarker,
                    server.opencodeEntryVersion(), server.configHasEntry(OPENCODE_CONFIG),
                    "node -e " + Container.shellQuote(opencodeEdit) + " remove",
                    "node -e " + Container.shellQuote(opencodeEdit) + " add")
            // The same edit of agy's config; the bridge is root's file from the build, and an image without it waits for a rebuild
            + reconcile(server, onAgentPath("agy") + " && " + onAgentPath("node") + " && [ -f " + McpStdioBridge.PATH + " ]",
                    antigravityMarker, server.antigravityEntryVersion(), server.configHasEntry(ANTIGRAVITY_CONFIG),
                    "node -e " + Container.shellQuote(antigravityEdit) + " remove",
                    "node -e " + Container.shellQuote(antigravityEdit) + " add");
    }

    /**
     * Shell reconciling one agent: {@code add} when granted and its marker or config does not
     * show {@code version}; {@code remove} once when not granted and the marker is there. Both
     * run through {@code isx_as_agent}, only when {@code present}, root's test that what they run
     * is on the agent's PATH ({@link #onAgentPath}), holds.
     */
    private static String reconcile(Server server, String present, String marker, String version, String hasEntry,
                                    String remove, String add) {
        return "if [ \"$" + server.shellVar() + "\" = 1 ]; then isx_have=; [ -e " + marker + " ] && read -r isx_have < " + marker + "; "
                + "{ [ \"$isx_have\" = " + version + " ] && " + hasEntry + "; } || { " + present
                + " && { isx_as_agent " + add
                + " && install -d -m 755 " + MARKER_DIR + " && printf '%s\\n' " + version + " > " + marker + "; }; }; "
                + "else [ -e " + marker + " ] && " + present
                + " && { isx_as_agent " + remove + "; rm -f " + marker + "; }; fi; ";
    }
}
