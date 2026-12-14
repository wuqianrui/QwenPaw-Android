package com.qwenpaw.chat.network

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xcrash.XCrash
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class AuthService {

    private val gson = Gson()

    data class LoginResponse(
        val token: String?,
        val username: String?,
        val detail: String?
    )

    suspend fun login(baseUrl: String, username: String, password: String): Result<LoginResponse> = withContext(Dispatchers.IO) {
        try {
            val url = URL("$baseUrl/api/auth/login")
            val connection = url.openConnection() as HttpURLConnection

            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.doInput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Accept", "application/json")
                connection.connectTimeout = 10000
                connection.readTimeout = 10000

                // 用 Gson 构造 JSON:用户名/密码里可能含双引号、反斜杠、换行、控制字符,
                // 手工字符串拼接过不了这些字符(密码含 " 时整个 JSON 会变成非法结构),
                // 交给序列化器统一做转义
                val requestBody = JsonObject().apply {
                    addProperty("username", username)
                    addProperty("password", password)
                    addProperty("expires_in", 0)
                }.toString()

                val outputStream = connection.outputStream
                val writer = OutputStreamWriter(outputStream, "UTF-8")
                writer.write(requestBody)
                writer.flush()
                writer.close()

                val responseCode = connection.responseCode
                val response = StringBuilder()

                if (responseCode in 200..<300) {
                    val inputStream = connection.inputStream
                    val reader = BufferedReader(InputStreamReader(inputStream, "UTF-8"))
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        response.append(line)
                    }
                    reader.close()

                    val loginResponse = gson.fromJson(response.toString(), LoginResponse::class.java)
                    if (loginResponse.token != null) {
                        Result.success(loginResponse)
                    } else {
                        Result.failure(Exception(loginResponse.detail ?: "Login failed"))
                    }
                } else {
                    val inputStream = connection.errorStream
                    if (inputStream != null) {
                        val reader = BufferedReader(InputStreamReader(inputStream, "UTF-8"))
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            response.append(line)
                        }
                        reader.close()
                    }
                    Result.failure(Exception("HTTP $responseCode: ${response.toString()}"))
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        }
    }
}