package dev.monet.app

/** How a debug launch can pick the API without going through Settings. */
enum class DebugApiOverride { FAKE, LOCAL }

/** Maps the `monet.api` launch extra to an override; anything unknown means "leave settings alone". */
fun debugApiOverride(extra: String?): DebugApiOverride? = when (extra) {
    "fake" -> DebugApiOverride.FAKE
    "local" -> DebugApiOverride.LOCAL
    else -> null
}

const val DEBUG_API_EXTRA = "monet.api"
const val DEBUG_LOCAL_API_URL = "http://10.0.2.2:8000"
