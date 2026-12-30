use std::time::Duration;

use reqwest::{Client, RequestBuilder, Response};

/// Working providers answer in a few seconds. One that takes longer than this accepted the
/// connection and forgot about it, and the person waiting deserves to know.
const ANSWER_LIMIT: Duration = Duration::from_secs(20);

/// Some providers lose a request now and then and answer the next one right away.
const FIRST_ANSWER_LIMIT: Duration = Duration::from_secs(6);

/// Builds a tuned HTTP client with connection pooling and TCP keep-alive for instant channel zapping.
pub fn build_http_client() -> Client {
    Client::builder()
        .pool_max_idle_per_host(8)
        .pool_idle_timeout(Duration::from_secs(60))
        .tcp_keepalive(Duration::from_secs(30))
        // Servers that work take connections in under a second. Some of a provider's now and then do not,
        // and asking again leads to another one.
        .connect_timeout(Duration::from_secs(2))
        .read_timeout(Duration::from_secs(30))
        // The same name the phone's own player uses, so providers treat both alike.
        .user_agent("KodoTV/1.0")
        .build()
        .expect("failed to build reqwest client")
}

/// Sends a request, giving up when the provider does not even begin to answer. What comes after the
/// headers may take longer.
pub async fn send_in_time(request: RequestBuilder) -> Result<Response, String> {
    send_within(ANSWER_LIMIT, request).await
}

/// Same as [`send_in_time`], but asks once more when the first request seems to have been lost. Both
/// share the same limit, so nobody waits longer for a provider that is down.
pub async fn send_again_if_lost(request: RequestBuilder) -> Result<Response, String> {
    let Some(first) = request.try_clone() else {
        return send_in_time(request).await;
    };
    match send_within(FIRST_ANSWER_LIMIT, first).await {
        Err(e) if e == NO_ANSWER => send_within(ANSWER_LIMIT - FIRST_ANSWER_LIMIT, request).await,
        answer => answer,
    }
}

async fn send_within(limit: Duration, request: RequestBuilder) -> Result<Response, String> {
    match tokio::time::timeout(limit, request.send()).await {
        Ok(answer) => answer.map_err(|e| e.to_string()),
        Err(_) => Err(NO_ANSWER.to_string()),
    }
}

const NO_ANSWER: &str = "no answer in time";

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
        match send_in_time(request).await {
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
                last_err = e;
                if last_err == NO_ANSWER {
                    break;
                }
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
