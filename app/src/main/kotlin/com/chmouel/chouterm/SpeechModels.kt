package com.chmouel.chouterm

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

private const val revision = "c2e03f26442ab2e4b9e14c3919a85eede2f86d84"

internal class SpeechModel(val name: String, val size: Int, private val sha256: String) {
    val languages = name.substringBefore('.').split('-')

    fun file(dir: File) = File(dir, name)
    fun installed(dir: File) = file(dir).length() == size.toLong()

    suspend fun download(dir: File, progress: (Int) -> Unit) = coroutineScope {
        val url = URL("https://raw.githubusercontent.com/dkaraush/tinyasr/$revision/models/$name")
        val connection = url.openConnection() as HttpURLConnection
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                connection.disconnect()
            }
        }
        try {
            connection.connectTimeout = 15000
            connection.readTimeout = 20000
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.inputStream.use { install(dir, it, progress) }
        } finally {
            closer.cancel()
        }
    }

    suspend fun install(dir: File, input: InputStream, progress: (Int) -> Unit) {
        val temp = File.createTempFile(name, ".part", dir)
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            var total = 0
            temp.outputStream().use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= size)
                    hash.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                    progress(total)
                }
            }
            check(total == size && hash.digest().joinToString("") { "%02x".format(it) } == sha256)
            check(temp.renameTo(file(dir)))
        } finally {
            temp.delete()
        }
    }
}

internal val detector = SpeechModel("silero_vad.onnx.gz", 1936861, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13")
internal val identifier = SpeechModel("tinylid.bin.gz", 3878012, "3c5a84e8ef21c8245f07a9fe1f3ea2c0bf1366b2a2db7ecc26668d491ecf8e79")
private val speechModels = listOf(
    SpeechModel("am.tzf.gz", 36730123, "51a75b6df8bdc1b1d220015c5a9849499dfe63b8e1c59b7e9d4fa5777f6bb827"),
    SpeechModel("ar.tzf.gz", 31288207, "5fe1ead077de58c3ad899b9ca8f25bf64797872ca8f8a380d41a8ed927e8cbb4"),
    SpeechModel("be.tzf.gz", 36771925, "550c75a2e67f7d9a8f9a294a30d174ea3d4e6823035ce7905581f034c406f744"),
    SpeechModel("bg-sr-hr-bs-sl-mk.tzf.gz", 36792926, "633afa5ce0d5f8395bf340c40d74135e8c688e9039d7a29b2f3793ceb1fe55a9"),
    SpeechModel("bn.tzf.gz", 35834382, "acf676cdf33b97072f83224a5af7af105f1a4d86d7e448b6a4afc5d387cba791"),
    SpeechModel("el.tzf.gz", 35845004, "d3f8672c1908d2bcc34c92ee33b32ea89deea0c0e94559b923d5b4a7f3cc2361"),
    SpeechModel("en-es-it-pt.tzf.gz", 32201841, "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20"),
    SpeechModel("en-fa.tzf.gz", 30111631, "026ec5da9f9eede7619f2c18e1fe2766a389dd6368f998572d2edc7cb9e36411"),
    SpeechModel("en-km.tzf.gz", 30127841, "3c967ecf85208ef859f8610084df306b844f01a82f072aeda1413f960774d590"),
    SpeechModel("en-ru-uk.tzf.gz", 33400935, "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"),
    SpeechModel("fa.tzf.gz", 35815700, "aaec798b1752cac92070a21f76ade1eb5773d118990345006f92891978a81514"),
    SpeechModel("fr-de.tzf.gz", 32274593, "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226"),
    SpeechModel("gu-bn-pa-si-or-as.tzf.gz", 38290793, "5199fb8981ed019731d7baa1b078043607814b9c10ee76f0ef741a4583d9c83d"),
    SpeechModel("he.tzf.gz", 37799563, "dcda824d137c690816796803af6dfccaab82beb3a1d9387e446803b12aa2d365"),
    SpeechModel("hi-mr-ur.tzf.gz", 31845599, "5f537351717b1770462a9d5b5c073e02a8f861b7610afcf517f7b7127cff3840"),
    SpeechModel("hu-fi-et.tzf.gz", 37774766, "1a9748a89206e1dd0d34111d36e9c26e6ce81118da9258287601adcaaebca353"),
    SpeechModel("id-ms.tzf.gz", 31307751, "6182c427226c7ac59e92690fb86cde8414eba8ecb41af1d048bfb19d0e552756"),
    SpeechModel("ja.tzf.gz", 38764152, "a45ae9ceefd835f445129186d305162ee40a2c7603b2c8bd762e4a51cbb303d7"),
    SpeechModel("ka-hy.tzf.gz", 36813389, "28977ea8f4dae34968e1bc8f717dc8c34773fdbad97e5991c4fa369e22e5d73b"),
    SpeechModel("kk-ky.tzf.gz", 37766871, "8cebf29c2f128fbbeed46a93681f47303dc80d0418a723671ba56fe2c2da1f06"),
    SpeechModel("ko.tzf.gz", 37771646, "90628502ceb88b0d06f7d47a0d01f2a2c5be7ff5df940050c8a58837396a24f0"),
    SpeechModel("ku.tzf.gz", 36787172, "9036cad19914bbdef6e57e75632c397bfea8a38fa2c247ac07098deb73e4b04a"),
    SpeechModel("lt-lv.tzf.gz", 36807639, "908d833e27a77289c20ff114b9567e45836d33eb7b79af037df649906b7d6991"),
    SpeechModel("mn.tzf.gz", 36715471, "4ad0c074a4996f2e7de27a96504b5967fb53dc218b1c701c7c7b34d87f50f295"),
    SpeechModel("my.tzf.gz", 35838550, "d0deec7b8c745e5f66424c3b98e745d300b0c5f881372a040216dfcbdffda7ce"),
    SpeechModel("nl-sv-no-da-is-af.tzf.gz", 38278216, "f3953e13b986071c11fc333ae6d9ca973fc0a67e9364fb5203e4ac7082e8d234"),
    SpeechModel("pl-cs-sk.tzf.gz", 31813790, "571550b959e5214de3d8426db75cf108eda63bb532795200c32f0838fbb91849"),
    SpeechModel("ro-sq.tzf.gz", 36809390, "3ded1e7a2330cf38ebabbf1521d90f91ab6f3c32fbf01be009910fc190546d91"),
    SpeechModel("ta-te-kn-ml.tzf.gz", 38749394, "650a602c38c3472f0edc7aed79419fa059dc1b8887dc2e49e2333503add04853"),
    SpeechModel("tg.tzf.gz", 36742404, "33eaf337b15c98673606e8865be06aa5847c329aed16fd623ac80cdf46592785"),
    SpeechModel("th-lo.tzf.gz", 36804890, "eb8454822468b5d6b84846cd51ad92b1714278d435cefb818f8b43de68916e5c"),
    SpeechModel("tk.tzf.gz", 36778359, "17c8a03f92f6a80f3d20536fea81b685b8fe801f7b2226c767cf0f27fb27c967"),
    SpeechModel("tr-az.tzf.gz", 31313514, "84120b4649fa4d0d44888ef149d03cac9e4cdfd895d3dd17739f07cc63c85f67"),
    SpeechModel("tt-ba.tzf.gz", 37754690, "ef115fb5378a2dfed47504c39383fb64a57561fdc417044e1732a2959b7feb7c"),
    SpeechModel("uz.tzf.gz", 34192850, "525696fb30a35ca5adb5615faec55553f451b9c2aa5401b33fa15bec2ae833b6"),
    SpeechModel("vi.tzf.gz", 36794081, "3181dd5e2382c447fb09e204b90dd43f5cf93d44dab32ee20bb2b162cee139bb"),
    SpeechModel("yue.tzf.gz", 39728127, "8e7cce5aed5c546930259bb7f0eb5073b72194c2a403775b5b30e00c32fec29e"),
    SpeechModel("zh.tzf.gz", 37248441, "5c381dab6ed388ac485c957835e3fe0d67edaebf00c98163b0666dabab478eea"),
)

internal fun languageName(code: String): String {
    val locale = Locale.forLanguageTag(code)
    return locale.getDisplayLanguage(locale).replaceFirstChar { it.titlecase(locale) }
}

internal val speechLanguages = speechModels.flatMap { it.languages }.distinct()
    .sortedBy { languageName(it) }

// Reuse installed packs and share downloads when selected languages overlap.
internal fun speechPacks(selected: Set<String>, dir: File): Map<String, SpeechModel> {
    val packs = mutableMapOf<String, SpeechModel>()
    val available = speechModels.filter { model -> model.languages.any { it in selected } }
    for (model in available.sortedWith(compareByDescending<SpeechModel> { it.installed(dir) }
        .thenByDescending { pack -> pack.languages.count { it in selected } })) {
        for (code in model.languages) if (code in selected) packs.putIfAbsent(code, model)
    }
    return packs
}

internal fun speechDownloads(packs: Map<String, SpeechModel>, dir: File): List<SpeechModel> =
    buildList {
        add(detector)
        if (packs.size > 1) add(identifier)
        addAll(packs.values.distinct())
    }.filterNot { it.installed(dir) }
