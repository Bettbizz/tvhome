package app.tvhome.launcher

import java.net.HttpURLConnection

/**
 * TMDB authentication.
 *
 * TMDB turned off the old v3 query-string key (`?api_key=...` now answers `status_code 7`,
 * "Invalid API key"), so every `api.themoviedb.org` call signs in with the v4 read access token
 * in an `Authorization: Bearer ...` header instead.
 */
internal object TmdbAuth {
    const val TOKEN =
        "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiI1NjM5ZjE1MzU3ZmVlYjMwZjk4MzkwNjQ0MmJlZDk5MyIsIm5iZiI6MTc5Mjg0MjA1Ni40OTksInN1YiI6IjZhZGM5OTQ4YjVlYTE5ZTJlMTdkM2UyNSIsInNjb3BlcyI6WyJhcGlfcmVhZCJdLCJ2ZXJzaW9uIjoxfQ.6MJ4owsaI0XQWbn6zocrefrsEVZuml-TXZ6wfEsFaUg"

    /** Signs a request to api.themoviedb.org. */
    fun apply(conn: HttpURLConnection) {
        conn.setRequestProperty("Authorization", "Bearer $TOKEN")
        conn.setRequestProperty("Accept", "application/json")
    }
}
