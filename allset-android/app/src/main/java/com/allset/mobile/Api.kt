package com.allset.mobile

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Local development API. For a hosted service, replace this with its HTTPS URL. */
internal object Api {
    const val BASE_URL = BuildConfig.API_BASE_URL

    fun request(path: String, method: String = "GET", token: String? = null, body: JSONObject? = null): JSONObject {
        val connection = (URL(BASE_URL + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 7000
            readTimeout = 12000
            setRequestProperty("Accept", "application/json")
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = if (response.isBlank()) JSONObject() else JSONObject(response)
            if (status !in 200..299) throw IOException(json.optString("error", "The request could not be completed."))
            return json
        } catch (e: IOException) {
            if (e.message?.contains("failed to connect", ignoreCase = true) == true || e.message?.contains("unable to resolve", ignoreCase = true) == true) {
                throw IOException("Could not connect to the AllSet server. Open allset-backend/start.command on your computer.")
            }
            throw e
        } finally {
            connection.disconnect()
        }
    }
}
