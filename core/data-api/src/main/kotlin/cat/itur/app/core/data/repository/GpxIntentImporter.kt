/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

@file:Suppress("MatchingDeclarationName")

package cat.itur.app.core.data.repository

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import cat.itur.app.core.model.GpxParser
import java.io.File

sealed interface GpxImportResult {
    data object Imported : GpxImportResult
    data object Rejected : GpxImportResult
    data object Ignored : GpxImportResult
}

/** Reads exactly the temporary URI permission supplied by Android's open/share intent. */
suspend fun GpxTrackRepository.importFrom(intent: Intent, resolver: ContentResolver): GpxImportResult {
    val parse = intent.gpxUri()?.let { uri ->
        { uri.openInputStream(resolver)?.use(GpxParser::parse) }
    }
    return importTrack(parse)
}

private fun Uri.openInputStream(resolver: ContentResolver) = when (scheme) {
    ContentResolver.SCHEME_FILE -> path?.let(::File)?.inputStream()
    else -> resolver.openInputStream(this)
}

private fun Intent.gpxUri(): Uri? = when (action) {
    Intent.ACTION_VIEW -> data
    Intent.ACTION_SEND -> getParcelableExtra(Intent.EXTRA_STREAM)
    else -> null
}
