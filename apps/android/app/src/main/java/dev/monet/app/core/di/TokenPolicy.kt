package dev.monet.app.core.di

/** Only an https endpoint may receive the signed-in session token. */
fun isSecureBaseUrl(baseUrl: String): Boolean = baseUrl.trim().startsWith("https://", ignoreCase = true)

/**
 * The bearer token for a request to [baseUrl]: the session token when the endpoint is https and the
 * user is signed in, otherwise the Settings dev token. The session token never goes over cleartext.
 */
fun bearerToken(baseUrl: String, sessionToken: String?, devToken: String): String =
    if (isSecureBaseUrl(baseUrl) && sessionToken != null) sessionToken else devToken
