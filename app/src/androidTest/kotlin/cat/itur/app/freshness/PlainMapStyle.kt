/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.freshness

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Answers every map request on the device with an empty white style, without network traffic. */
internal object PlainMapStyle {
    private const val HTTP_OK = 200
    private const val STYLE =
        """{"version":8,"sources":{},"layers":[{"id":"background","type":"background",""" +
            """"paint":{"background-color":"#ffffff"}}]}"""

    fun httpClient(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(HTTP_OK)
                .message("OK")
                .body(STYLE.toResponseBody("application/json".toMediaType()))
                .build()
        }
        .build()
}
