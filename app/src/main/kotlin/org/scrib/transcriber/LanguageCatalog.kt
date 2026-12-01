package org.scrib.transcriber

data class LanguageOption(
    val nameRes: Int,
    val recommendedFileName: String,
    val noteRes: Int,
    val code: String
)

object LanguageCatalog {

    private const val BASE_EN = "ggml-base.en-q8_0.bin"
    private const val BASE = "ggml-base-q8_0.bin"
    private const val SMALL = "ggml-small-q8_0.bin"

    val LANGUAGES: List<LanguageOption> = listOf(
        LanguageOption(R.string.lang_indonesian, SMALL, R.string.note_multi_small, "id"),
        LanguageOption(R.string.lang_english, SMALL, R.string.note_multi_small, "en")
    )
}
