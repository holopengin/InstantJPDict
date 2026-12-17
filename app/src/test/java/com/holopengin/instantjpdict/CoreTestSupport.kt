package com.holopengin.instantjpdict

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.holopengin.instantjpdict.data.CoreDatabase
import uniffi.nav_graph_core.DictionaryHandle
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Shared fixtures for tests exercising the real shared core on the host JVM. */
internal object CoreTestSupport {

    data class TermRow(
        val kanji: String,
        val reading: String,
        val definitions: String,
        val tags1: String = "",
        val rules: String = "",
        val tags2: String = "",
        val popularity: Int = 0,
    )

    data class KanjiRow(
        val kanji: String,
        val onyomi: String = "",
        val kunyomi: String = "",
        val definitions: String,
    )

    fun inMemory(): CoreDatabase = CoreDatabase(DictionaryHandle.openInMemory())

    suspend fun importDictionary(
        core: CoreDatabase,
        title: String,
        terms: List<TermRow> = emptyList(),
        kanji: List<KanjiRow> = emptyList(),
        builtIn: Boolean = false,
        catalogId: String? = null,
    ): Int {
        val file = File.createTempFile("core-test-", ".zip")
        try {
            ZipOutputStream(FileOutputStream(file)).use { zip ->
                zip.putNextEntry(ZipEntry("index.json"))
                zip.write(
                    JsonObject().apply { addProperty("title", title) }
                        .toString().toByteArray(Charsets.UTF_8)
                )
                zip.closeEntry()
                if (terms.isNotEmpty()) {
                    zip.putNextEntry(ZipEntry("term_bank_1.json"))
                    val rows = JsonArray()
                    terms.forEach { row ->
                        rows.add(
                            JsonArray().apply {
                                add(row.kanji)
                                add(row.reading)
                                add(row.tags1)
                                add(row.rules)
                                add(row.popularity)
                                add(parseJson(row.definitions))
                                add(1)
                                add(row.tags2)
                            }
                        )
                    }
                    zip.write(rows.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                if (kanji.isNotEmpty()) {
                    zip.putNextEntry(ZipEntry("kanji_bank_1.json"))
                    val rows = JsonArray()
                    kanji.forEach { row ->
                        rows.add(
                            JsonArray().apply {
                                add(row.kanji)
                                add(row.onyomi)
                                add(row.kunyomi)
                                add("")
                                add(parseJson(row.definitions))
                            }
                        )
                    }
                    zip.write(rows.toString().toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
            return core.importZipFile(file, builtIn = builtIn, catalogId = catalogId)
                .getOrThrow()
        } finally {
            file.delete()
        }
    }

    fun parseJson(value: String) = try {
        JsonParser.parseString(value)
    } catch (_: Throwable) {
        JsonPrimitive(value)
    }
}
