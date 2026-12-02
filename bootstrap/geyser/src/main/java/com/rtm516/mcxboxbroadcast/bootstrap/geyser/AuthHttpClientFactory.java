package com.rtm516.mcxboxbroadcast.bootstrap.geyser;

import net.lenni0451.commons.httpclient.HttpClient;
import net.lenni0451.commons.httpclient.constants.ContentTypes;
import net.lenni0451.commons.httpclient.constants.HttpHeaders;
import net.lenni0451.commons.httpclient.executor.HttpClientExecutor;
import net.lenni0451.commons.httpclient.retry.RetryConfig;
import net.raphimc.minecraftauth.MinecraftAuth;

/** Supplies MinecraftAuth's HTTP settings while selecting the Java executor directly. */
public final class AuthHttpClientFactory {
    private AuthHttpClientFactory() {
    }

    public static HttpClient createHttpClient() {
        return createHttpClient("MinecraftAuth/" + MinecraftAuth.VERSION);
    }

    public static HttpClient createHttpClient(String userAgent) {
        // The ExecutorType enum probes all optional transports during initialization, even for HTTP_CLIENT.
        return new HttpClient(HttpClientExecutor::new)
            .setConnectTimeout(5_000)
            .setReadTimeout(30_000)
            .setCookieManager(null)
            .setFollowRedirects(false)
            .setRetryConfig(new RetryConfig(0, 50))
            .setHeader(HttpHeaders.ACCEPT, ContentTypes.APPLICATION_JSON.toString())
            .setHeader(HttpHeaders.ACCEPT_LANGUAGE, "en-US,en")
            .setHeader(HttpHeaders.USER_AGENT, userAgent);
    }
}
