package com.topsort.analytics.banners

import android.content.Context
import android.graphics.drawable.ColorDrawable
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageResult
import coil.request.SuccessResult

/**
 * Makes every creative load, from memory, without the network. A banner reports its render and
 * arms its impression only once the creative has loaded, and the stand-in URL in [bannerWinner]
 * never does. Undo with [Coil.reset].
 *
 * The request still goes through Coil, so the creative loads only into a view attached to a
 * window: Coil parks a request for a detached view until it is attached.
 */
internal fun loadEveryCreative(context: Context) {
    val succeed = object : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
            SuccessResult(ColorDrawable(0), chain.request, DataSource.MEMORY)
    }
    Coil.setImageLoader(ImageLoader.Builder(context).components { add(succeed) }.build())
}

/**
 * Makes every creative fail to load, without the network: a real failed lookup depends on the
 * emulator's DNS and can outlast any sensible wait. Undo with [Coil.reset].
 */
internal fun failEveryCreative(context: Context) {
    val fail = object : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
            ErrorResult(null, chain.request, IllegalStateException("creative unavailable"))
    }
    Coil.setImageLoader(ImageLoader.Builder(context).components { add(fail) }.build())
}
