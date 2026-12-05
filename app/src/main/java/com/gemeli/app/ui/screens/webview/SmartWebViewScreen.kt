package com.gemeli.app.ui.screens.webview

import android.annotation.SuppressLint
import android.net.http.SslError
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.gemeli.app.core.network.PrivateIpGuard
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URLConnection

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SmartWebViewScreen(
    baseUrl: String,
    gatewayIp: String,
    username: String,
    password: String,
    routerClient: OkHttpClient? = null,
    onBack: () -> Unit
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    BackHandler(enabled = true) {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onBack()
        }
    }

    val injectAutoFill: () -> Unit = {
        val safeUser = JSONObject.quote(username)
        val safePass = JSONObject.quote(password)
        val js = """
            (function() {
                var u = $safeUser;
                var p = $safePass;
                var inputs = document.querySelectorAll('input');
                var passField = null;
                var userField = null;
                for (var i = 0; i < inputs.length; i++) {
                    var el = inputs[i];
                    if (el.type === 'password' && !passField) passField = el;
                    if ((el.type === 'text' || el.type === 'email') && !userField) userField = el;
                }
                if (userField && u) {
                    userField.value = u;
                    userField.dispatchEvent(new Event('input', { bubbles: true }));
                }
                if (passField && p) {
                    passField.value = p;
                    passField.dispatchEvent(new Event('input', { bubbles: true }));
                }
            })();
        """.trimIndent()
        webViewRef?.evaluateJavascript(js, null)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "رجوع")
                }

                Text(
                    text = "راوتر $gatewayIp",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                if (routerClient == null) {
                    FilledTonalButton(
                        onClick = injectAutoFill,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoFixHigh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "ملء تلقائي",
                            maxLines = 1,
                            softWrap = false,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }

                IconButton(onClick = { webViewRef?.reload() }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "حدّث")
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            if (routerClient != null) {
                Text(
                    text = "عرض صفحة الراوتر. تسجيل الدخول والتعديلات من شاشات Gemeli.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }

            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.builtInZoomControls = true
                        settings.displayZoomControls = false
                        if (routerClient != null) settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val host = request?.url?.host ?: return true
                                return !(host == gatewayIp && PrivateIpGuard.isPrivateLanIp(host))
                            }

                            override fun shouldInterceptRequest(
                                view: WebView,
                                request: WebResourceRequest
                            ): WebResourceResponse? = routerClient?.let {
                                loadRouterResource(it, request, gatewayIp)
                            }

                            @SuppressLint("WebViewClientOnReceivedSslError")
                            override fun onReceivedSslError(
                                view: WebView?,
                                handler: SslErrorHandler?,
                                error: SslError?
                            ) {
                                val errHost = runCatching { android.net.Uri.parse(error?.url).host }.getOrNull()
                                if (errHost == gatewayIp && PrivateIpGuard.isPrivateLanIp(errHost)) {
                                    handler?.proceed()
                                } else {
                                    handler?.cancel()
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (routerClient == null && (username.isNotBlank() || password.isNotBlank())) {
                                    injectAutoFill()
                                }
                            }
                        }
                        loadUrl(baseUrl)
                        webViewRef = this
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

private fun loadRouterResource(
    client: OkHttpClient,
    request: WebResourceRequest,
    gatewayIp: String
): WebResourceResponse {
    val url = request.url.toString().toHttpUrlOrNull()
    if (url == null || url.host != gatewayIp || !PrivateIpGuard.isPrivateLanIp(url.host)) {
        return pageMessage(403, "Forbidden", "العنوان خارج صفحة الراوتر")
    }
    if (request.method != "GET") {
        return pageMessage(405, "Method Not Allowed", "ارجع لتسجيل الدخول والتعديلات من شاشات Gemeli")
    }

    return try {
        val response = client.newCall(Request.Builder().url(url).build()).execute()
        val body = response.body
        if (body == null || response.code in 300..399) {
            response.close()
            return pageMessage(502, "Bad Gateway", "تعذر تحميل محتوى الراوتر")
        }
        val type = body.contentType()
        val mime = type?.let { "${it.type}/${it.subtype}" }
            ?: URLConnection.guessContentTypeFromName(url.encodedPath)
            ?: "application/octet-stream"
        val headers = response.headers.toMultimap()
            .filterKeys { it.lowercase() !in setOf("set-cookie", "transfer-encoding", "content-encoding", "content-length", "connection") }
            .mapValues { (_, values) -> values.joinToString(", ") }
        WebResourceResponse(
            mime,
            type?.charset()?.name(),
            response.code,
            response.message.ifBlank { "Router response" },
            headers,
            body.byteStream()
        )
    } catch (_: IOException) {
        pageMessage(502, "Bad Gateway", "تعذر الاتصال بصفحة الراوتر. جرّب تسجيل الدخول من التطبيق وانسخ التقرير لو المشكلة مستمرة.")
    }
}

private fun pageMessage(code: Int, reason: String, text: String): WebResourceResponse =
    WebResourceResponse("text/plain", "UTF-8", code, reason, emptyMap(), text.byteInputStream())
