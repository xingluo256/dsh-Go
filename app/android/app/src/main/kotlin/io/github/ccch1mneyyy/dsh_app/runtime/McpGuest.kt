package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * User-added MCP servers, written into the guest as one more `--patch` overlay next to the
 * App's own ([PhoneGuest] uses the same mechanism with `@deepseek-ai/dsh-mcp-client`).
 *
 * Stored in the app's own files dir (`mcp-servers.json`, owner-only) so a runtime reset keeps
 * the list; the overlay `/opt/dsh-app/mcp/user-mcp.patch.yml` is regenerated at every start.
 *
 * Two transports, exactly what DSH's mcp-client understands:
 *  - `stdio`     `command` + `args` + optional `env`;
 *  - `http`      `url` + optional `headers` (Streamable HTTP, e.g. an IDA MCP server).
 *
 * Nothing here guesses a working server: the row is inserted as given and DSH reports the
 * outcome in its log (`mcp-client(<name>)` lines), which the App shows unfiltered.
 */
object McpGuest {
    const val GUEST_DIR = "/opt/dsh-app/mcp"
    const val PATCH = "$GUEST_DIR/user-mcp.patch.yml"
    private const val STORE = "mcp-servers.json"
    private const val WEB_PATCH_ARG = "--patch /etc/dsh-app/dsh-web.patch.yml"
    private const val DSH_WEB = "/usr/local/bin/dsh web"
    private val NAME = Regex("[A-Za-z0-9_-]{1,32}")

    data class Server(
        val name: String,
        val transport: String,
        val command: String = "",
        val args: List<String> = emptyList(),
        val env: Map<String, String> = emptyMap(),
        val url: String = "",
        val headers: Map<String, String> = emptyMap(),
        val enabled: Boolean = true,
        val timeoutMs: Long = 120_000L,
    ) {
        /** One row as the Dart side and the settings list read it. */
        fun toMap(): Map<String, Any?> = mapOf(
            "name" to name,
            "transport" to transport,
            "command" to command,
            "args" to args,
            "env" to env,
            "url" to url,
            "headers" to headers,
            "enabled" to enabled,
            "timeoutMs" to timeoutMs,
        )
    }

    /** DSH's own rule for a server namespace: what the model sees as `mcp__<name>__tool`. */
    fun validName(name: String): Boolean = NAME.matches(name)

    private fun store(context: Context): File = File(context.filesDir, STORE)

    /** The saved list; an unreadable store is an empty list, never a crash at start. */
    fun servers(context: Context): List<Server> = try {
        val file = store(context)
        if (!file.isFile) emptyList() else parse(file.readText())
    } catch (_: Exception) {
        emptyList()
    }

    private fun parse(raw: String): List<Server> {
        val array = JSONArray(raw)
        return (0 until array.length()).mapNotNull { index ->
            val o = array.optJSONObject(index) ?: return@mapNotNull null
            val name = o.optString("name").trim()
            val transport = o.optString("transport").ifEmpty { "stdio" }
            if (name.isEmpty() || !NAME.matches(name)) return@mapNotNull null
            Server(
                name = name,
                transport = if (transport == "http") "http" else "stdio",
                command = o.optString("command"),
                args = strings(o.optJSONArray("args")),
                env = pairs(o.optJSONObject("env")),
                url = o.optString("url"),
                headers = pairs(o.optJSONObject("headers")),
                enabled = o.optBoolean("enabled", true),
                timeoutMs = o.optLong("timeoutMs", 120_000L).coerceIn(5_000L, 660_000L),
            )
        }
    }

    private fun strings(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).map { array.optString(it) }.filter { it.isNotEmpty() }
    }

    private fun pairs(o: JSONObject?): Map<String, String> {
        if (o == null) return emptyMap()
        val out = linkedMapOf<String, String>()
        for (key in o.keys()) out[key] = o.optString(key)
        return out
    }

    /** Replaces the list; refuses rows DSH itself would reject (bad name, no command/url). */
    fun save(context: Context, servers: List<Server>) {
        val json = JSONArray()
        for (s in servers) {
            require(NAME.matches(s.name)) { "server name must match [A-Za-z0-9_-]{1,32}: ${s.name}" }
            if (s.transport == "stdio") require(s.command.isNotBlank()) { "stdio server needs a command" }
            else require(s.url.startsWith("http")) { "http server needs an http(s) url" }
            val obj = JSONObject()
            obj.put("name", s.name)
            obj.put("transport", s.transport)
            obj.put("command", s.command)
            obj.put("args", JSONArray(s.args))
            obj.put("env", objectOf(s.env))
            obj.put("url", s.url)
            obj.put("headers", objectOf(s.headers))
            obj.put("enabled", s.enabled)
            obj.put("timeoutMs", s.timeoutMs)
            json.put(obj)
        }
        val file = store(context)
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.writeText(json.toString())
        tmp.setReadable(true, true)
        if (!tmp.renameTo(file)) throw IOException("cannot save ${file.path}")
        tmp.delete()
    }

    /**
     * The overlay YAML for the enabled rows, or null when there is nothing to add. Commands and
     * URLs are single-quoted plainly so nothing is evaluated.
     */
    fun patchYaml(context: Context): String? {
        val rows = servers(context).filter { it.enabled }
        if (rows.isEmpty()) return null
        val text = StringBuilder()
        text.append("# dsh-app: user MCP servers. The DSH App rewrites this file at every engine start and\n")
        text.append("# passes it with --patch; edits do not survive.\n")
        text.append("- insert:\n")
        for (row in rows) {
            text.append("    - id: dsh-app-mcp-").append(row.name).append('\n')
            text.append("      name: '@deepseek-ai/dsh-mcp-client'\n")
            text.append("      config:\n")
            text.append("        serverName: ").append(row.name).append('\n')
            if (row.transport == "stdio") {
                text.append("        transport: stdio\n")
                text.append("        command: ").append(yaml(row.command)).append('\n')
                if (row.args.isEmpty()) {
                    text.append("        args: []\n")
                } else {
                    text.append("        args:\n")
                    for (arg in row.args) text.append("          - ").append(yaml(arg)).append('\n')
                }
                if (row.env.isNotEmpty()) {
                    text.append("        env:\n")
                    for ((k, v) in row.env) {
                        text.append("          ").append(k).append(": ").append(yaml(v)).append('\n')
                    }
                }
            } else {
                text.append("        transport: streamable-http\n")
                text.append("        url: ").append(yaml(row.url)).append('\n')
                if (row.headers.isNotEmpty()) {
                    text.append("        headers:\n")
                    for ((k, v) in row.headers) {
                        text.append("          ").append(yaml(k)).append(": ").append(yaml(v)).append('\n')
                    }
                }
            }
            text.append("        toolCallTimeoutMs: ").append(row.timeoutMs).append('\n')
            // One bad server must not take the whole engine down with it.
            text.append("        failOnStartupError: false\n")
        }
        return text.toString()
    }

    /** Writes the overlay into the guest; returns whether the launch should pass it. */
    fun writeFiles(context: Context, rootfs: File): Boolean {
        val yaml = patchYaml(context)
        val target = File(rootfs, PATCH.removePrefix("/"))
        if (yaml == null) {
            target.delete()
            return false
        }
        val dir = target.parentFile ?: return false
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val tmp = File(dir, ".user-mcp.patch.yml.tmp")
        try {
            tmp.writeText(yaml)
            // The guest (and root, under chroot) must be able to read its own overlay.
            tmp.setReadable(true, false)
            return tmp.renameTo(target)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** Adds the overlay to the `dsh web` command, like [PhoneGuest.launchArg]. */
    fun launchArg(arg: String): String? {
        val web = arg.indexOf("$DSH_WEB ")
        if (web < 0 || arg.indexOf("$DSH_WEB ", web + 1) >= 0 || arg.contains("--profile")) return null
        val patch = arg.indexOf(WEB_PATCH_ARG, web)
        val at = if (patch >= 0 && arg.indexOf(WEB_PATCH_ARG, patch + 1) < 0) {
            patch + WEB_PATCH_ARG.length
        } else {
            web + DSH_WEB.length
        }
        return arg.substring(0, at) + " --patch $PATCH" + arg.substring(at)
    }

    /** A ready-to-edit IDA row: IDA's MCP server listens on loopback inside the same guest. */
    fun idaTemplate(port: Int = 13337): Server = Server(
        name = "ida",
        transport = "http",
        url = "http://127.0.0.1:$port/mcp",
        timeoutMs = 300_000L,
    )

    private fun objectOf(values: Map<String, String>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in values) obj.put(k, v)
        return obj
    }

    private fun yaml(value: String): String = "'" + value.replace("'", "''") + "'"
}