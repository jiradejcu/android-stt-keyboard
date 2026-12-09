package com.voicekb.data

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Packs the dataset into one zip: manifest.jsonl, the clip WAVs, corpus.txt, corrections.json. */
object Exporter {
    fun export(ctx: Context): File {
        val store = TrainingStore(ctx)
        store.writeManifest()
        val outDir = File(ctx.cacheDir, "export").apply { deleteRecursively(); mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val zip = File(outDir, "voicekb-data-$stamp.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { zos ->
            store.root.walkTopDown().filter { it.isFile }.forEach { f ->
                // WAV is already incompressible-ish; STORED would need CRCs, so just deflate fast.
                zos.putNextEntry(ZipEntry(f.relativeTo(store.root).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return zip
    }
}
