package com.sebialex.agent.domain.tools

import java.io.File
import com.sebialex.agent.data.shell.SandboxShell
import com.sebialex.agent.data.shell.Shell
import com.sebialex.agent.data.shell.SharedTerminal
import com.sebialex.agent.data.shell.TerminalOrigin
import com.sebialex.agent.data.shell.ToolCheck
import com.sebialex.agent.data.web.WebGateway
import com.sebialex.agent.data.web.hostOf
import com.sebialex.agent.data.workspace.Workspace
import com.sebialex.agent.domain.markdown.LineDiff
import com.sebialex.agent.domain.model.FileAttachment
import com.sebialex.agent.domain.model.SourceRef
import com.sebialex.agent.domain.model.ToolCall
import com.sebialex.agent.domain.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Executes tool calls against the workspace, sandbox shell and web gateway. */
class ToolExecutor(
    private val workspace: Workspace,
    private val shell: Shell,
    /** The conversation's shared terminal: the agent's commands run (and show up) there, with the user's. */
    val terminal: SharedTerminal = SharedTerminal(shell),
    private val web: WebGateway,
    /** Earlier conversations, read-only. Null when this runtime has no access to them. */
    private val memory: ConversationMemory? = null,
    /** Image model for generate_image; null when none is set up. */
    private val images: ImageGenerator? = null,
    /** Video model for generate_video; null when none is set up. */
    private val videos: com.sebialex.agent.data.llm.VideoGenerator? = null,
    /** What is remembered about the user (user_memory); null when this runtime cannot access it. */
    private val userMemory: com.sebialex.agent.data.persistence.UserMemoryStore? = null,
) {
    suspend fun execute(call: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        try {
            when (call) {
                is ToolCall.WebSearch -> {
                    val hits = web.search(call.query, call.images)
                    ToolResult(
                        call.callId, true,
                        hits.joinToString("\n\n") { "${it.title}\n${it.url}\n${it.snippet}" }.ifEmpty { "no results" },
                        searchHits = hits,
                    )
                }
                is ToolCall.WebFetch -> {
                    val page = web.fetch(call.url)
                    val text = page.text.ifBlank { "(the page had no readable text)" }
                    val images = if (page.images.isEmpty()) "" else
                        "\n\nImages on this page (download_file a URL into the workspace, then view_image the saved file to look at it):\n" +
                            page.images.joinToString("\n") { "- $it" }
                    // A page only counts as a source when it actually returned readable content.
                    val sources = if (page.text.isNotBlank()) listOf(SourceRef(page.url, hostOf(page.url), page.title, snippetOf(page.text))) else emptyList()
                    ToolResult(call.callId, true, text + images, sources = sources)
                }
                is ToolCall.Shell -> {
                    // Programs the command needs are looked up first: a missing yt-dlp or ffmpeg
                    // gets a clear "not installed, install with …" instead of a pointless run.
                    val missing = missingPrograms(call.command)
                    if (missing != null) {
                        val message = ToolCheck.missingMessage(missing)
                        terminal.note(TerminalOrigin.AGENT, call.command, message, 127)
                        ToolResult(call.callId, false, message, exitCode = 127)
                    } else {
                        val r = terminal.run(TerminalOrigin.AGENT, call.command)
                        ToolResult(call.callId, r.exitCode == 0, r.output, exitCode = r.exitCode)
                    }
                }
                is ToolCall.AttachFiles -> attach(call)
                is ToolCall.CopyFile -> ExtraTools.copy(workspace, call)
                is ToolCall.FileInfo -> ExtraTools.info(workspace, call)
                is ToolCall.ZipFiles -> ExtraTools.zip(workspace, call)
                is ToolCall.UnzipFile -> ExtraTools.unzip(workspace, call)
                is ToolCall.GenerateImage -> ExtraTools.image(workspace, images, call)
                is ToolCall.GenerateVideo -> ExtraTools.video(workspace, videos, call)
                is ToolCall.CheckTools -> {
                    val names = call.tools.map { it.trim() }.filter { it.matches(Regex("^[A-Za-z0-9][A-Za-z0-9._+-]*$")) }.distinct()
                    if (names.isEmpty()) ToolResult(call.callId, false, "No valid program names given.")
                    else shell.which(names)?.let { ToolResult(call.callId, true, ToolCheck.report(it)) }
                        ?: ToolResult(call.callId, false, "Could not check: the Termux environment did not answer. See Settings > General > Sandbox.")
                }
                is ToolCall.ReadFile -> {
                    // Imported photos and other binaries would only reach the model as noise.
                    val f = workspace.resolve(call.path)
                    if (f.isFile && DocumentTools.handles(f.name)) {
                        ToolResult(call.callId, true, DocumentTools.extract(f))
                    } else if (f.isFile && isBinary(f)) {
                        ToolResult(call.callId, true, "binary file, ${f.length()} bytes (${call.path}). Use the python tool to inspect it.")
                    } else ToolResult(call.callId, true, workspace.read(call.path))
                }
                is ToolCall.WriteFile -> {
                    val w = workspace.write(call.path, call.content)
                    val (added, removed) = if (w.previous != null) LineDiff.counts(w.previous, call.content)
                    else call.content.trimEnd('\n').count { it == '\n' } + 1 to 0
                    val attachment = FileAttachment(
                        path = w.virtualPath,
                        name = w.virtualPath.substringAfterLast('/'),
                        baseSnapshot = w.snapshotId,
                        added = added,
                        removed = removed,
                        updatedAt = System.currentTimeMillis(),
                    )
                    ToolResult(call.callId, true, "wrote ${call.content.length} bytes to ${w.virtualPath}", attachment = attachment)
                }
                is ToolCall.Python -> runPython(call)
                is ToolCall.Memory -> runMemory(call)
                is ToolCall.UserMemory -> runUserMemory(call)
                is ToolCall.ListFiles -> FileTools.list(workspace, call)
                is ToolCall.SearchFiles -> FileTools.search(workspace, call)
                is ToolCall.EditFile -> FileTools.edit(workspace, call)
                is ToolCall.Document -> DocumentTools.run(workspace, call)
                is ToolCall.MoveFile -> {
                    workspace.move(call.from, call.to)
                    ToolResult(call.callId, true, "moved ${workspace.toVirtual(call.from)} to ${workspace.toVirtual(call.to)}")
                }
                is ToolCall.DeleteFile -> {
                    workspace.delete(call.path, recursive = true)
                    ToolResult(call.callId, true, "deleted ${workspace.toVirtual(call.path)}")
                }
                is ToolCall.DownloadFile -> NetTools.download(workspace, call)
                is ToolCall.HttpRequest -> NetTools.request(call)
                is ToolCall.DeviceInfo -> ToolResult(call.callId, true, NetTools.deviceInfo())
                is ToolCall.CarData -> {
                    val report = com.sebialex.agent.obd.diag.CarDataHub.report()
                        ?: return@withContext ToolResult(
                            call.callId, false,
                            "No car scan yet. Ask the user to open the Scanner tab, connect the ELM327 adapter and read live data or fault codes first.",
                        )
                    ToolResult(call.callId, true, report)
                }
                is ToolCall.CarLiveData -> {
                    val hub = com.sebialex.agent.obd.diag.CarDataHub
                    val stale = hub.latest == null || (hub.lastSampleAgeMs() ?: 60_000L) > 20_000L
                    if (stale) {
                        ToolResult(
                            call.callId, false,
                            "No fresh car data (last sample is too old). Ask the user to open the Scanner tab with the ELM327 " +
                                "adapter connected - live sampling only runs while the Scanner is open.",
                        )
                    } else {
                        val seconds = call.seconds.coerceIn(5, 120)
                        // The Scanner keeps feeding the hub while we wait; this is the watch window.
                        kotlinx.coroutines.delay(seconds * 1000L)
                        val trends = hub.trends(seconds + 5)
                        ToolResult(
                            call.callId, true,
                            trends ?: "No sensor readings were captured in the ${seconds}s watch window.",
                        )
                    }
                }
                is ToolCall.CarTrips -> {
                    val db = com.sebialex.agent.obd.storage.TripStore.db
                        ?: return@withContext ToolResult(call.callId, false, "The trip journal is not available on this install.")
                    val trips = db.recentTrips(20)
                    if (trips.isEmpty()) {
                        ToolResult(
                            call.callId, true,
                            "The trip journal is empty. Trips are recorded automatically whenever the Scanner is connected to a car.",
                        )
                    } else {
                        ToolResult(call.callId, true, "${db.tripCount()} trips stored, newest first:\n\n" + trips.joinToString("\n\n") { it.describe() })
                    }
                }
                is ToolCall.CarLocation -> {
                    // Fast path: the Scanner's listener keeps a fresh fix while it is open.
                    // Otherwise ask the platform for one fix on the spot, so GPS works even
                    // with the Scanner closed.
                    val cached = com.sebialex.agent.data.obd.CarBridge.lastFix
                    val fix = cached?.takeIf { System.currentTimeMillis() - it.atMs < 15_000 }
                        ?: com.sebialex.agent.data.obd.StandaloneGps.freshFix()
                    if (fix == null) {
                        val reason = if (!com.sebialex.agent.data.obd.StandaloneGps.hasPermission())
                            "No location permission. Ask the user to grant the app location access " +
                                "(system Settings > Apps > Car Scanner AI Helper > Permissions > Location)."
                        else
                            "No GPS fix right now. Ask the user to step outside or near a window and try again " +
                                "(GPS needs a view of the sky), or open the Scanner tab which streams location continuously."
                        ToolResult(call.callId, false, reason)
                    } else {
                        val age = (System.currentTimeMillis() - fix.atMs) / 1000
                        ToolResult(
                            call.callId, true,
                            buildString {
                                append("GPS fix (${age}s old): lat ${"%.5f".format(fix.latitude)}, lon ${"%.5f".format(fix.longitude)}")
                                fix.accuracyM?.let { append(", ±${"%.0f".format(it)} m") }
                                fix.speedKmh?.let { append(", speed ${"%.1f".format(it)} km/h") }
                                fix.headingDeg?.let { append(", heading ${"%.0f".format(it)}°") }
                                fix.altitudeM?.let { append(", altitude ${"%.0f".format(it)} m") }
                            },
                        )
                    }
                }
                is ToolCall.CarWeather -> carWeather(call)
                is ToolCall.CarCodes -> {
                    val reader = com.sebialex.agent.data.obd.CarBridge.codeReader
                    if (reader == null) {
                        ToolResult(
                            call.callId, false,
                            "The Scanner has not been opened in this session, so there is no adapter to read codes from. " +
                                "Ask the user to open the Scanner tab and connect the ELM327 adapter first.",
                        )
                    } else {
                        ToolResult(call.callId, true, reader())
                    }
                }
                is ToolCall.CarVin -> {
                    val reader = com.sebialex.agent.data.obd.CarBridge.vinReader
                    if (reader == null) {
                        ToolResult(
                            call.callId, false,
                            "The Scanner has not been opened in this session, so there is no adapter to read the VIN from. " +
                                "Ask the user to open the Scanner tab and connect the ELM327 adapter first.",
                        )
                    } else {
                        ToolResult(call.callId, true, reader())
                    }
                }
                is ToolCall.TorqueSpecs ->
                    ToolResult(call.callId, true, com.sebialex.agent.obd.diag.TorqueSpecs.lookup(call.component))
                is ToolCall.CarWatch -> carWatch(call)
                is ToolCall.CarPulse -> carPulse(call)
                is ToolCall.ViewImage -> viewImage(call)
                is ToolCall.PreviewWebapp -> previewWebapp(call)
                // Answered by the orchestrator through the chat (ChatTools); never run on the device.
                is ToolCall.AskUser, is ToolCall.Todo, is ToolCall.SpawnSubagent, is ToolCall.MainConversation ->
                    ToolResult(call.callId, false, "This tool is only available in the chat.")
                is ToolCall.Invalid -> ToolResult(call.callId, false, call.reason)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(call.callId, false, e.message ?: e.javaClass.simpleName, exitCode = if (call is ToolCall.Shell || call is ToolCall.Python) 1 else null)
        }
    }

    /**
     * Resolves each file to attach; a requested human-readable name renames the file in its
     * folder first (keeping its extension, never overwriting another file). Missing files fail
     * the call with the reason, the others are still attached. A spec may also be an http(s) URL:
     * it is downloaded into the workspace (like download_file) and the saved file is attached, so
     * sending an image from a search result or a web page takes one call instead of two.
     */
    private fun attach(call: ToolCall.AttachFiles): ToolResult {
        val done = mutableListOf<FileAttachment>()
        val lines = mutableListOf<String>()
        for (spec in call.files.take(MAX_ARTIFACTS)) {
            val f = if (spec.path.startsWith("http://") || spec.path.startsWith("https://")) {
                runCatching { NetTools.fetchTo(workspace, spec.path, null).file }.getOrNull()
                    ?: run { lines += "${spec.path}: could not download it (not attached)"; continue }
            } else runCatching { workspace.resolve(spec.path) }.getOrNull()
            if (f == null || !f.isFile) {
                lines += "${spec.path}: no such file (not attached)"
                continue
            }
            var file: java.io.File = f
            val wanted = spec.name?.let { friendlyName(it, f) }
            if (wanted != null && wanted != f.name) {
                val stem = wanted.substringBeforeLast('.', wanted)
                val dotExt = if ('.' in wanted) "." + wanted.substringAfterLast('.') else ""
                var target = java.io.File(f.parentFile, wanted)
                var n = 2
                // Never overwrite another file: "Name (2).mp4", "Name (3).mp4", ...
                while (target.exists()) target = java.io.File(f.parentFile, "$stem (${n++})$dotExt")
                runCatching { workspace.move(workspace.virtualOf(f), workspace.virtualOf(f.parentFile!!).trimEnd('/') + "/" + target.name) }
                    .onSuccess { file = target }
                    .onFailure { lines += "${spec.path}: could not rename to \"$wanted\" (${it.message}); attached as ${f.name}" }
            }
            val path = workspace.virtualOf(file)
            done += FileAttachment(path = path, name = file.name, updatedAt = file.lastModified().takeIf { it > 0 } ?: System.currentTimeMillis())
            lines += "attached $path (${file.length()} bytes)"
        }
        if (call.files.size > MAX_ARTIFACTS) lines += "only the first $MAX_ARTIFACTS files were attached"
        return ToolResult(call.callId, done.isNotEmpty(), lines.joinToString("\n").ifEmpty { "nothing to attach" }, artifacts = done)
    }

    /** A safe file name from what the model asked for, keeping the original extension. */
    private fun friendlyName(requested: String, original: java.io.File): String? {
        var name = requested.trim().substringAfterLast('/').replace(Regex("[\\\\:*?\"<>|\\u0000-\\u001f]"), " ")
            .replace(Regex("\\s+"), " ").trim().trim('.').take(120)
        if (name.isEmpty()) return null
        val ext = original.extension
        if (ext.isNotEmpty() && !name.endsWith(".$ext", ignoreCase = true)) name = "$name.$ext"
        return name
    }

    /**
     * Programs used by [command] that are not installed, or null when the command can just run
     * (nothing to check, it installs something itself, or the lookup could not answer).
     */
    private fun missingPrograms(command: String): List<String>? {
        if (ToolCheck.installs(command) || ToolCheck.changesPath(command)) return null
        val programs = ToolCheck.programs(command, shell.builtins)
        if (programs.isEmpty()) return null
        val found = shell.which(programs) ?: return null
        return programs.filter { found[it] == null }.ifEmpty { null }
    }

    /** Loads a workspace image (or video frames) so the brain can show it to the model. */
    /**
     * Checks that [ToolCall.PreviewWebapp.path] is a folder with an index.html (or an .html file,
     * served from its folder) and offers it as a Preview card. Nothing is started here: the
     * preview window runs its own local server only while it is open.
     */
    private fun previewWebapp(call: ToolCall.PreviewWebapp): ToolResult {
        val f = workspace.resolve(call.path)
        val (folder, entry) = when {
            f.isDirectory -> f to "index.html"
            f.isFile && f.extension.lowercase() in setOf("html", "htm") -> f.parentFile!! to f.name
            f.isFile -> return ToolResult(call.callId, false, "${workspace.virtualOf(f)} is not an HTML file: pass the folder with index.html.")
            else -> return ToolResult(call.callId, false, "${call.path}: no such folder")
        }
        val label = workspace.virtualOf(folder)
        if (!File(folder, entry).isFile) {
            val pages = folder.listFiles().orEmpty().filter { it.isFile && it.extension.lowercase() in setOf("html", "htm") }.map { it.name }
            return ToolResult(
                call.callId, false,
                "$label has no $entry" + if (pages.isEmpty()) "." else ". HTML files there: ${pages.joinToString(", ")} (pass one as the path).",
            )
        }
        val title = call.title?.trim()?.takeIf { it.isNotEmpty() } ?: folder.name.ifEmpty { "Web app" }
        return ToolResult(
            call.callId, true,
            "Preview of $label/$entry is offered to the user as a card; it opens in the app's preview window, served " +
                "from this folder by a local server. Later changes to the files show when the user reloads it.",
            preview = com.sebialex.agent.domain.model.WebPreview(label, title, entry),
        )
    }

    private fun viewImage(call: ToolCall.ViewImage): ToolResult {
        val f = workspace.resolve(call.path)
        if (!f.isFile) return ToolResult(call.callId, false, "${call.path}: no such file")
        val label = workspace.virtualOf(f)
        val images = com.sebialex.agent.data.workspace.ImageEncoder.load(f, label)
        if (images.isEmpty()) return ToolResult(call.callId, false, "$label is not an image or video that can be shown.")
        val what = if (images.size == 1) "The image $label" else "${images.size} frames of $label"
        return ToolResult(call.callId, true, "$what follows in the next message.", images = images)
    }

    private fun runMemory(call: ToolCall.Memory): ToolResult {
        val m = memory ?: return ToolResult(call.callId, false, "Conversation memory is not available.")
        val id = call.conversationId?.trim().orEmpty()
        return when (call.action) {
            "list_conversations" -> ToolResult(call.callId, true, m.list(call.query))
            "summarize_conversation" -> if (id.isEmpty()) ToolResult(call.callId, false, "summarize_conversation needs conversation_id.")
                else ToolResult(call.callId, true, m.summarize(id))
            "read_conversation" -> if (id.isEmpty()) ToolResult(call.callId, false, "read_conversation needs conversation_id.")
                else ToolResult(call.callId, true, m.read(id, call.offset))
            else -> ToolResult(call.callId, false, "Unknown action \"${call.action}\". Use one of: ${com.sebialex.agent.domain.model.MEMORY_ACTIONS.joinToString(", ")}.")
        }
    }

    /** Applies the user_memory action; every change is visible (and reversible) in Settings > Memory. */
    private suspend fun runUserMemory(call: ToolCall.UserMemory): ToolResult {
        val store = userMemory ?: return ToolResult(call.callId, false, "Remembering about the user is not available in this conversation.")
        return when (call.action) {
            "remember" -> {
                val text = call.text ?: return ToolResult(call.callId, false, "remember needs text.")
                val saved = store.remember(text, call.topic.orEmpty())
                    ?: return ToolResult(call.callId, false, "The memory list is full. Forget or update an entry instead.")
                ToolResult(call.callId, true, "remembered: ${saved.text}" + (if (saved.topic.isNotBlank()) " (${saved.topic})" else ""))
            }
            "update" -> {
                val id = call.id ?: return ToolResult(call.callId, false, "update needs id.")
                val text = call.text ?: return ToolResult(call.callId, false, "update needs text.")
                val changed = store.update(id, text, call.topic.orEmpty())
                if (changed) ToolResult(call.callId, true, "updated memory $id: $text")
                else ToolResult(call.callId, false, "No memory with id $id. Call list first.")
            }
            "forget" -> {
                val id = call.id ?: return ToolResult(call.callId, false, "forget needs id.")
                val forgotten = store.forget(id)
                if (forgotten) ToolResult(call.callId, true, "forgot memory $id")
                else ToolResult(call.callId, false, "No memory with id $id. Call list first.")
            }
            "list" -> {
                val list = store.all()
                if (list.isEmpty()) ToolResult(call.callId, true, "Nothing remembered yet.")
                else ToolResult(call.callId, true, list.joinToString("\n") { "${it.id}: ${it.text}" + (if (it.topic.isNotBlank()) " (${it.topic})" else "") })
            }
            else -> ToolResult(call.callId, false, "Unknown action \"${call.action}\". Use one of: ${com.sebialex.agent.domain.model.USER_MEMORY_ACTIONS.joinToString(", ")}.")
        }
    }

    /** A short, single-paragraph excerpt of a page for the source preview card. */
    private fun snippetOf(text: String): String {
        val flat = text.replace(Regex("\\s+"), " ").trim()
        if (flat.length <= SNIPPET_CHARS) return flat
        val cut = flat.take(SNIPPET_CHARS)
        return cut.substringBeforeLast(' ', cut).trimEnd(',', ';', ':', '-') + "\u2026"
    }

    private companion object {
        const val SNIPPET_CHARS = 280
        const val MAX_ARTIFACTS = 12
        const val MISSING_PYTHON = "Python is not installed in Termux. Run `pkg install -y python` with the shell tool, then retry."
    }

    private fun isBinary(f: java.io.File): Boolean = f.inputStream().use { input ->
        val buf = ByteArray(8192)
        val n = input.read(buf)
        n > 0 && (0 until n).any { buf[it] == 0.toByte() }
    }

    /**
     * Saves the code as a script in the workspace, pip-installs the requested packages, then runs
     * it with Termux's Python from the shell's current directory. A failed install is a failed
     * step with pip's real output; the script is not run in that case.
     */
    private fun runPython(call: ToolCall.Python): ToolResult {
        val script = workspace.write(call.scriptPath, call.code).virtualPath
        val out = StringBuilder()
        if (call.packages.isNotEmpty()) {
            val pkgs = call.packages.joinToString(" ") { SandboxShell.shellQuote(it) }
            val install = terminal.run(TerminalOrigin.AGENT, "python -m pip install $pkgs")
            out.append("$ pip install ").append(call.packages.joinToString(" ")).append('\n')
            if (install.output.isNotEmpty()) out.append(install.output).append('\n')
            if (install.exitCode == 127) out.append(MISSING_PYTHON).append('\n')
            if (install.exitCode != 0) {
                return ToolResult(call.callId, false, out.toString().trimEnd(), exitCode = install.exitCode)
            }
            out.append('\n')
        }
        val r = terminal.run(TerminalOrigin.AGENT, "python ${SandboxShell.shellQuote("/workspace$script")}")
        if (call.packages.isNotEmpty()) out.append("$ python ").append(call.scriptName).append('\n')
        out.append(r.output)
        // 127 from Termux's bash = command not found: Python itself is not installed yet.
        if (r.exitCode == 127 && "not found" in r.output) out.append('\n').append(MISSING_PYTHON)
        return ToolResult(call.callId, r.exitCode == 0, out.toString().trimEnd(), exitCode = r.exitCode)
    }

    /**
     * car_weather: current conditions + a short forecast from Open-Meteo (free, no key) for
     * the given coordinate or the car's last GPS fix. Cold rain, heat and headwind all change
     * what a symptom means, so the diagnosis gets the weather as context.
     */
    private suspend fun carWeather(call: ToolCall.CarWeather): ToolResult {
        val lat = call.lat ?: com.sebialex.agent.data.obd.CarBridge.lastFix?.latitude
        val lon = call.lon ?: com.sebialex.agent.data.obd.CarBridge.lastFix?.longitude
        if (lat == null || lon == null) {
            return ToolResult(
                call.callId, false,
                "No location: there is no GPS fix yet and no coordinates were given. Ask for the car's location first " +
                    "(car_location), or pass lat/lon explicitly.",
            )
        }
        val text = weatherText(lat, lon, call.hours.coerceIn(1, 24))
            ?: return ToolResult(call.callId, false, "Weather request failed (open-meteo may be unreachable).")
        return ToolResult(call.callId, true, text)
    }

    /** Open-Meteo current + hourly forecast as a compact text block; null when unreachable/malformed. */
    private suspend fun weatherText(lat: Double, lon: Double, hours: Int): String? {
        val url = "https://api.open-meteo.com/v1/forecast?latitude=${"%.3f".format(lat)}&longitude=${"%.3f".format(lon)}" +
            "&current=temperature_2m,precipitation,wind_speed_10m,weather_code" +
            "&hourly=temperature_2m,precipitation,wind_speed_10m&forecast_hours=$hours"
        val (code, body) = withContext(kotlinx.coroutines.Dispatchers.IO) { httpGet(url) }
        if (code != 200) return null
        return try {
            val root = org.json.JSONObject(body)
            val cur = root.getJSONObject("current")
            val sb = StringBuilder()
            sb.append("Weather at ${"%.3f".format(lat)}, ${"%.3f".format(lon)}: ")
                .append("${cur.optDouble("temperature_2m", Double.NaN)}°C, ")
                .append("precip ${cur.optDouble("precipitation", 0.0)} mm last hour, ")
                .append("wind ${cur.optDouble("wind_speed_10m", Double.NaN)} km/h")
                .append("\nNext ${hours}h:")
            val hourly = root.getJSONObject("hourly")
            val times = hourly.getJSONArray("time")
            val temps = hourly.getJSONArray("temperature_2m")
            val rain = hourly.getJSONArray("precipitation")
            val wind = hourly.getJSONArray("wind_speed_10m")
            var rainTotal = 0.0
            for (i in 0 until minOf(hours, times.length())) {
                rainTotal += rain.optDouble(i, 0.0)
                sb.append("\n- ${times.optString(i)}: ${temps.optDouble(i, Double.NaN)}°C, ")
                    .append("${rain.optDouble(i, 0.0)} mm, ${wind.optDouble(i, Double.NaN)} km/h wind")
            }
            sb.append("\nTotal expected rain in the window: ${"%.1f".format(rainTotal)} mm")
            sb.toString()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * car_pulse: heart rate from the user's watch via Health Connect (Samsung Health on
     * Samsung phones). A stress/adrenaline proxy - spikes near braking or fault-scare moments
     * are the signal. Read-only, on-device, and every failure is a plain sentence.
     */
    private suspend fun carPulse(call: ToolCall.CarPulse): ToolResult {
        val pulse = com.sebialex.agent.data.health.PulseBridge
        if (!pulse.available()) {
            return ToolResult(
                call.callId, false,
                "No Health Connect on this device, so no heart-rate source (it needs a watch or band " +
                    "that syncs to Samsung Health / Health Connect - Android 9 phones without the Health " +
                    "Connect module can't provide it).",
            )
        }
        if (!pulse.granted()) {
            return ToolResult(
                call.callId, false,
                "Heart rate is not allowed yet. Ask the user to enable it in Settings > Car scanner " +
                    "> Heart rate (a Health Connect dialog will ask once).",
            )
        }
        val summary = pulse.summary(call.minutes.coerceIn(1, 120))
            ?: return ToolResult(
                call.callId, true,
                "No heart-rate readings in the last ${call.minutes} min (watch not worn or not syncing).",
            )
        val recent = summary.samples.takeLast(8)
            .joinToString(", ") { "${it.bpm} bpm" }
        return ToolResult(call.callId, true, summary.describe() + "\nRecent: $recent")
    }

    /**
     * car_watch: the unlimited live watch. Merged OBD+GPS rows are appended at 1 Hz by the
     * Scanner's poll loop while recording; this branch starts/status/stop it. On stop the
     * whole window lands in the workspace as a CSV the agent can crunch with python.
     */
    private suspend fun carWatch(call: ToolCall.CarWatch): ToolResult {
        val store = com.sebialex.agent.data.obd.CarWatchStore
        return when (call.action) {
            "start" -> {
                if (store.recording) {
                    ToolResult(call.callId, true, "A watch is already running (${store.count()} rows, ${store.elapsedMs() / 1000}s). Use action=\"status\" to read it or \"stop\" to finish.")
                } else {
                    val fix = com.sebialex.agent.data.obd.CarBridge.lastFix
                    val weather = if (fix != null) {
                        runCatching { weatherText(fix.latitude, fix.longitude, 3) }.getOrNull()?.lineSequence()?.firstOrNull()
                    } else null
                    store.start(weather)
                    ToolResult(
                        call.callId, true,
                        buildString {
                            append("Watching the car live: OBD readings + GPS merged at 1 Hz, unlimited duration. ")
                            append("It runs until you call car_watch with action=\"stop\" (which also saves a CSV) or the adapter disconnects. ")
                            append("Check in any time with action=\"status\".")
                            weather?.let { append("\n$it") }
                            pulseNote()?.let { append(it) }
                            if (fix == null) append("\n(No GPS fix yet - rows will carry OBD data only until the fix arrives.)")
                        },
                    )
                }
            }
            "stop" -> {
                if (!store.stop()) {
                    ToolResult(call.callId, true, "No watch was running.")
                } else {
                    val rows = store.all()
                    if (rows.isEmpty()) {
                        ToolResult(call.callId, true, "Watch stopped - nothing was recorded (no live data reached the Scanner while it ran).")
                    } else {
                        val csv = watchCsv(rows)
                        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date(rows.first().timeMs))
                        val path = "car_watch_$stamp.csv"
                        val written = runCatching { workspace.write(path, csv) }.getOrNull()
                        ToolResult(call.callId, true, watchSummary(rows) + "\n\n" +
                            (written?.let { "Full window (${rows.size} rows) saved to ${it.virtualPath} - analyze it with python (pandas or plain csv)." }
                                ?: "The workspace refused the CSV write; the summary above is all that was kept."))
                    }
                }
            }
            else -> { // status
                if (!store.recording) {
                    ToolResult(
                        call.callId, true,
                        "No watch is running. Start one with action=\"start\" to merge OBD + GPS at 1 Hz for as long as you like " +
                            "(the Scanner must be connected).",
                    )
                } else {
                    val recent = store.recent(30)
                    val stateNote = when {
                        store.paused -> "\n(PAUSED - engine off for over 5 minutes; rows resume automatically when it restarts. GPS and weather tools keep working.)"
                        store.engineOff -> "\n(ENGINE OFF - rows continue and carry engine_off=true; GPS keeps updating. Rows pause after 5 minutes of engine off.)"
                        else -> ""
                    }
                    ToolResult(call.callId, true, watchSummary(store.all(), live = true) + stateNote + pulseNote() + "\n\nLast samples:\n" +
                        recent.joinToString("\n") { watchRowLine(it) })
                }
            }
        }
    }

    /** One-line heart-rate context for the watch output; null when no pulse source. */
    private suspend fun pulseNote(): String? {
        val s = com.sebialex.agent.data.health.PulseBridge.summary(5) ?: return null
        return "\n(Pulse last 5 min: min ${s.minBpm}, avg ${s.avgBpm}, max ${s.maxBpm} bpm)"
    }

    /** Per-sensor stats over the whole window + GPS distance estimate. */
    private fun watchSummary(rows: List<com.sebialex.agent.data.obd.CarWatchStore.Row>, live: Boolean = false): String {
        val sb = StringBuilder()
        sb.append(if (live) "Watch running: " else "Watch window: ")
            .append("${rows.size} rows, ${(rows.last().timeMs - rows.first().timeMs) / 1000}s of data")
        com.sebialex.agent.data.obd.CarWatchStore.weatherNote?.let { sb.append("\n$it") }
        val keys = rows.first().values.keys
        for (k in keys) {
            val vs = rows.mapNotNull { it.values[k] }
            if (vs.size < 2) continue
            sb.append("\n- $k: min ${"%.1f".format(vs.min())}, avg ${"%.1f".format(vs.average())}, max ${"%.1f".format(vs.max())}")
        }
        // Distance from the GPS speed channel (m/s integrated over the 1 s rows).
        var meters = 0.0
        for (r in rows) r.gpsSpeedKmh?.let { meters += it / 3.6 }
        if (meters > 50) sb.append("\n- GPS distance: ${"%.2f".format(meters / 1000)} km")
        return sb.toString()
    }

    private fun watchRowLine(r: com.sebialex.agent.data.obd.CarWatchStore.Row): String {
        val vals = r.values.entries.joinToString(" ") { (k, v) -> "$k=${v?.let { "%.1f".format(it) } ?: "-"}" }
        val gps = r.gpsSpeedKmh?.let { " gps=${"%.1f".format(it)}" } ?: ""
        val pos = if (r.latitude != null && r.longitude != null) " @${"%.4f".format(r.latitude)},${"%.4f".format(r.longitude)}" else ""
        val off = if (r.engineOff) " [ENGINE OFF]" else ""
        return "${r.timeMs / 1000}: $vals$gps$pos$off"
    }

    /** The full window as CSV (header + one row per sample; engine_off flags the ignition-off stretches). */
    private fun watchCsv(rows: List<com.sebialex.agent.data.obd.CarWatchStore.Row>): String {
        val keys = rows.flatMap { it.values.keys }.distinct()
        val sb = StringBuilder()
        sb.append("time_iso,gps_speed_kmh,lat,lon,engine_off")
        keys.forEach { sb.append(",$it") }
        sb.append('\n')
        val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
        for (r in rows) {
            sb.append(iso.format(java.util.Date(r.timeMs)))
                .append(',')
                .append(r.gpsSpeedKmh?.let { "%.2f".format(it) } ?: "")
                .append(',')
                .append(r.latitude?.let { "%.5f".format(it) } ?: "")
                .append(',')
                .append(r.longitude?.let { "%.5f".format(it) } ?: "")
                .append(',')
                .append(if (r.engineOff) "1" else "0")
            for (k in keys) {
                sb.append(',').append(r.values[k]?.let { "%.2f".format(it) } ?: "")
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /** Tiny GET with a cap on the response (open-meteo answers are a few KB). */
    private fun httpGet(url: String): Pair<Int, String> {
        val conn = (java.net.URI(url).toURL().openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("User-Agent", "car-scaner-ai-helper/0.2")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            code to String(bytes.take(256 * 1024).toByteArray(), Charsets.UTF_8)
        } finally {
            runCatching { conn.disconnect() }
        }
    }
}
