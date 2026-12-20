package ru.lumastack.lumawork

import java.io.IOException
import okhttp3.Interceptor
import okhttp3.OkHttpClient

internal object LocalHttpTransport {
    var interceptor: Interceptor? = null
}

internal fun appHttpBuilder(): OkHttpClient.Builder = OkHttpClient.Builder().apply {
    if (BuildConfig.LOCAL_ONLY) {
        addInterceptor(LocalHttpTransport.interceptor ?: Interceptor {
            throw IOException("Local transport is unavailable")
        })
    }
}
