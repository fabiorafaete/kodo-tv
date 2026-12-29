use std::time::Duration;

use reqwest::Client;

/// Builds a tuned HTTP client with connection pooling and TCP keep-alive for instant channel zapping.
pub fn build_http_client() -> Client {
    Client::builder()
        .pool_max_idle_per_host(8)
        .pool_idle_timeout(Duration::from_secs(60))
        .tcp_keepalive(Duration::from_secs(30))
        .connect_timeout(Duration::from_secs(10))
        .read_timeout(Duration::from_secs(30))
        // The same name the phone's own player uses, so providers treat both alike.
        .user_agent("KodoTV/1.0")
        .build()
        .expect("failed to build reqwest client")
}

/// Fetches a URL with short exponential backoff on transient failures (`waitForNetwork`-style).
/// Returns `(final_url_after_redirects, body_text)`.
pub async fn fetch_text_with_final_url(
    client: &Client,
    url: &str,
    max_attempts: usize,
) -> Result<(String, String), String> {
    fetch_playlist(client, url, None, max_attempts).await
}

/// Same as [`fetch_text_with_final_url`], but keeps the playlist's own `User-Agent` when it has one.
pub async fn fetch_playlist(
    client: &Client,
    url: &str,
    user_agent: Option<&str>,
    max_attempts: usize,
) -> Result<(String, String), String> {
    let mut last_err = String::new();
    for attempt in 0..max_attempts.max(1) {
        let mut request = client.get(url);
        if let Some(ua) = user_agent {
            request = request.header(reqwest::header::USER_AGENT, ua);
        }
        match request.send().await {
            Ok(resp) if resp.status().is_success() => {
                let final_url = resp.url().to_string();
                return resp
                    .text()
                    .await
                    .map(|body| (final_url, body))
                    .map_err(|e| format!("read body error: {e}"));
            }
            Ok(resp) => {
                last_err = format!("HTTP {}", resp.status());
                if resp.status().is_client_error() {
                    break;
                }
            }
            Err(e) => {
                last_err = e.to_string();
            }
        }
        if attempt + 1 < max_attempts {
            tokio::time::sleep(Duration::from_millis(150 * (attempt as u64 + 1))).await;
        }
    }
    Err(last_err)
}

pub async fn fetch_text_with_retry(client: &Client, url: &str, max_attempts: usize) -> Result<String, String> {
    fetch_text_with_final_url(client, url, max_attempts)
        .await
        .map(|(_, body)| body)
}
