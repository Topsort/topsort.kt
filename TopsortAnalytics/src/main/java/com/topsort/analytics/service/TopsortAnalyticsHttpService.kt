package com.topsort.analytics.service

import androidx.annotation.VisibleForTesting
import com.topsort.analytics.Cache
import com.topsort.analytics.core.HttpClient
import com.topsort.analytics.core.HttpResponse
import com.topsort.analytics.model.auctions.ApiConstants
import com.topsort.analytics.model.Event

internal object TopsortAnalyticsHttpService {

    val httpClient: HttpClient = HttpClient("${ApiConstants.BASE_API_URL}${ApiConstants.EVENTS_ENDPOINT}")

    // Volatile: written from tests, read from WorkManager threads.
    @Volatile
    private var serviceInstance: Service = buildService()

    val service: Service
        get() = serviceInstance

    /**
     * Sets a mock implementation for testing purposes
     */
    @VisibleForTesting
    fun setMockService(mockService: Service) {
        serviceInstance = mockService
    }

    /**
     * Resets to the default implementation
     */
    @VisibleForTesting
    fun resetToDefaultService() {
        serviceInstance = buildService()
    }

    private fun buildService(): Service {
        return object : Service {
            private fun reportSerializedEvent(json: String): HttpResponse {
                return httpClient.post(json, Cache.token.ifEmpty { null })
            }

            override fun reportEvents(body: String): HttpResponse {
                return reportSerializedEvent(body)
            }

            override fun reportEvent(event: Event): HttpResponse {
                return reportSerializedEvent(event.toJsonObject().toString())
            }
        }
    }

    interface Service {
        /** Posts a `/v2/events` body that may hold several arrays of events. */
        fun reportEvents(body: String): HttpResponse

        fun reportEvent(event: Event): HttpResponse
    }
}
