package ai.djb.agent.core

/**
 * The on-device model: what it costs to keep, and what it may be allowed to do.
 *
 * This is the half of the training loop that runs on the phone. The training itself does
 * not: it happens on a borrowed GPU (see `training/colab-finetune.ipynb`), and what comes
 * back is a file. That distinction is the whole design, and it is not a limitation to be
 * papered over — a phone cannot run backpropagation over a billion weights, and claiming
 * otherwise would be the same lie as claiming the pupil has "trained" before it has.
 *
 * Pure, so every rule here is testable without a phone, a file, or a network.
 */
object LocalModel {

    /**
     * Where a model may come from.
     *
     * A downloaded weight file is executable in every way that matters: it is parsed by
     * native code. So the source decides what is acceptable, and there is deliberately no
     * "trusted localhost" or "my own server" entry.
     */
    enum class Origin(val label: String) {
        /** Published by Google, fetched from Google's own distribution. */
        OFFICIAL("منشور رسميًا"),

        /** On Hugging Face under a pinned revision, with the commit hash recorded. */
        HUB("مستودع نماذج بمراجعة مثبَّتة"),

        /**
         * Anything else — a link from a chat, an IP address, a file share.
         * Refused, and the refusal explains itself rather than failing quietly.
         */
        UNKNOWN("مصدر غير موثوق"),
    }

    /** One model the app knows how to run, with the numbers that decide whether it can. */
    data class Size(
        val id: String,
        val label: String,
        /** Download size in bytes; what the owner is agreeing to store. */
        val bytes: Long,
        /** Peak RAM while generating, in bytes. Larger than the file: context and cache. */
        val peakRamBytes: Long,
        /** Weights per parameter, for the estimate shown before a download. */
        val params: Long = 0,
    ) {
        val megabytes: Long get() = bytes / (1024 * 1024)
    }

    /**
     * Models that are known to work on a phone in this class, with real numbers.
     *
     * Sizes are the published quantised files, and peak RAM is estimated generously —
     * under-estimating memory is how an app gets killed by the OS mid-answer, which looks
     * like a crash rather than a limit.
     */
    val catalog: List<Size> = listOf(
        Size(
            id = "gemma-3-1b-it-q4",
            label = "Gemma 3 1B (Q4)",
            bytes = 700L * 1024 * 1024,
            peakRamBytes = 2_000L * 1024 * 1024,
            params = 1_000_000_000,
        ),
        Size(
            id = "qwen2.5-1.5b-instruct-q4",
            label = "Qwen2.5 1.5B (Q4)",
            bytes = 1_000L * 1024 * 1024,
            peakRamBytes = 2_600L * 1024 * 1024,
            params = 1_500_000_000,
        ),
        Size(
            id = "llama-3.2-3b-instruct-q4",
            label = "Llama 3.2 3B (Q4)",
            bytes = 2_000L * 1024 * 1024,
            // Measured generously on purpose: weights plus KV cache plus the runtime's own
            // buffers. Under-estimating here gets the app killed mid-answer, which the
            // owner experiences as a crash rather than as "this phone is too small".
            peakRamBytes = 4_800L * 1024 * 1024,
            params = 3_000_000_000,
        ),
    )

    fun byId(id: String): Size? = catalog.firstOrNull { it.id == id }

    /** The biggest model this phone can actually hold, or null when none can. */
    fun bestFor(totalRamBytes: Long, freeDiskBytes: Long): Size? =
        catalog
            .filter { fits(it, totalRamBytes, freeDiskBytes) }
            .maxByOrNull { it.params }

    /**
     * Whether a model can run here.
     *
     * Two separate walls, and conflating them hides the real cause: RAM is needed while
     * answering, disk only while storing. A phone with plenty of space and no memory fails
     * at generation time, which is the worst possible moment to discover it.
     */
    fun fits(model: Size, totalRamBytes: Long, freeDiskBytes: Long): Boolean {
        val usableRam = usableRam(totalRamBytes)
        return model.peakRamBytes <= usableRam && model.bytes + marginFor(model) <= freeDiskBytes
    }

    /**
     * How much of the phone's memory one app can realistically hold.
     *
     * Not a round number picked for comfort: on an 8GB phone the system, the launcher and
     * whatever else is running leave far less than 8GB, and Android's low-memory killer
     * does not negotiate. 45% refuses the configurations that look fine on paper and die
     * in the background — which is the failure the owner would never connect to model size.
     */
    fun usableRam(totalRamBytes: Long): Long = (totalRamBytes * 0.45).toLong()

    /** Room for the partial download and the merge step, so a download cannot fill the disk. */
    fun marginFor(model: Size): Long = (model.bytes / 10).coerceAtLeast(64L * 1024 * 1024)

    /** Why a model does not fit, in the terms the owner can act on. */
    fun whyNot(model: Size, totalRamBytes: Long, freeDiskBytes: Long): String = when {
        fits(model, totalRamBytes, freeDiskBytes) -> ""
        model.peakRamBytes > usableRam(totalRamBytes) ->
            "يحتاج ${gb(model.peakRamBytes)} ذاكرة، وهاتفك يعطي التطبيق نحو ${gb(usableRam(totalRamBytes))}."
        else ->
            "يحتاج ${gb(model.bytes + marginFor(model))} مساحة، والمتاح ${gb(freeDiskBytes)}."
    }

    private fun gb(bytes: Long): String = "%.1fGB".format(bytes.toDouble() / (1024 * 1024 * 1024))

    /**
     * Whether a source may be downloaded from.
     *
     * Checked before the request, not after: a refusal that arrives after 700MB of traffic
     * has already been spent is not a refusal.
     */
    fun originOf(url: String): Origin {
        val u = url.trim().lowercase()
        if (u.isEmpty()) return Origin.UNKNOWN
        // Plain http is not acceptable for weights: the file is executable, and an on-path
        // attacker replacing it is the whole attack.
        if (!u.startsWith("https://")) return Origin.UNKNOWN
        val host = u.removePrefix("https://").substringBefore('/').substringBefore(':')
        return when {
            host == "huggingface.co" || host.endsWith(".huggingface.co") -> Origin.HUB
            host == "storage.googleapis.com" || host.endsWith(".googleapis.com") -> Origin.OFFICIAL
            host == "dl.google.com" || host == "ai.google.dev" -> Origin.OFFICIAL
            // Everything else: an IP, a CDN someone spun up, a shortened link. There is no
            // allowlist bypass here on purpose — weights from a stranger are code.
            else -> Origin.UNKNOWN
        }
    }

    /**
     * Whether a downloaded file may be loaded.
     *
     * A checksum is mandatory. "It downloaded completely" is not verification: the failure
     * mode is not a truncated file, it is a *valid* file that is not the one we asked for.
     * An empty expected hash is refused rather than treated as "no constraint".
     */
    fun acceptable(origin: Origin, expectedSha256: String, actualSha256: String): Boolean =
        origin != Origin.UNKNOWN &&
            expectedSha256.length == 64 &&
            actualSha256.length == 64 &&
            expectedSha256.equals(actualSha256, ignoreCase = true)

    /** Free space needed before a download starts, including the safety margin. */
    fun requiredDisk(model: Size): Long = model.bytes + marginFor(model)

    /**
     * Whether the local model should answer instead of a provider.
     *
     * Ordered by what is cheapest to check and most catastrophic to get wrong. The pupil's
     * ladder is asked *after* the model is known to be loadable: a model that cannot run is
     * not a pupil, it is an error waiting to happen inside a background task.
     */
    fun shouldAnswerLocally(
        enabled: Boolean,
        modelReady: Boolean,
        phase: Mentorship.Phase,
        hasMatch: Boolean,
    ): Boolean {
        if (!enabled || !modelReady) return false
        // Same rule as the distilled memory, for the same reason: a task it was never
        // taught is not a task it may guess at just because it has weights now.
        if (!hasMatch) return false
        return phase == Mentorship.Phase.INDEPENDENT || phase == Mentorship.Phase.MATURE
    }

    /**
     * The honest sentence for the UI.
     *
     * Written to be read before the download, because after it the owner has already spent
     * the space and will rationalise the decision.
     */
    const val honestyNote: String =
        "التدريب لا يحدث على الهاتف — أستحيل ذلك. الذي يحدث: تجربتي تُصدَّر، تُدرَّب على " +
            "GPU مستعار (Colab مجاني أو مزوّد مدفوع)، ويعود النموذج ملفًا. الهاتف يشغّله فقط. " +
            "ونموذج صغير مدرَّب على مئات الأمثلة قد يكون أسوأ من برومبت جيد — لهذا لا أستبدله " +
            "بالبرومبت إلا إذا تفوّق عليه في القياس."

    /** What a local model is allowed to do while it is being evaluated. */
    const val trialRule: String =
        "أول ٢٠ مهمة بالنموذج المحلي تُقارَن بالمزوّد على نفس الأسئلة. إن لم يتفوّق بفارق " +
            "واضح، يبقى المزوّد هو المجيب والنموذج المحلي للتجربة فقط."
}
