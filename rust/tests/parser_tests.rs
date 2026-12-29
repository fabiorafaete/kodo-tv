//! What becomes of the lists that providers send.

use smart_iptv_core::models::ContentKind;
use smart_iptv_core::parser::{parse_m3u, parse_xtream_categories, parse_xtream_live, parse_xtream_vod};

#[test]
fn parses_m3u_with_logos_categories_and_numbers() {
    let sample = r#"#EXTM3U
#EXTINF:-1 tvg-chno="44" tvg-logo="https://img.example/44.png" group-title="Notícias",Canal 44 News
https://stream.example/44.m3u8
#EXTINF:-1 tvg-logo="https://img.example/esporte.png" group-title="Esportes",Esporte HD
https://stream.example/esporte.m3u8
"#;
    let cat = parse_m3u(sample);
    assert_eq!(cat.categories.len(), 2);
    assert_eq!(cat.channels.len(), 2);
    assert_eq!(cat.channels[0].number, 44);
    assert_eq!(cat.channels[0].name, "Canal 44 News");
    assert_eq!(
        cat.channels[0].logo_url.as_deref(),
        Some("https://img.example/44.png")
    );
    assert_eq!(cat.channels[1].number, 45);
}

#[test]
fn parses_xtream_live_vod_and_handles_invalid_json() {
    let cats_json = r#"[{"category_id":"10","category_name":"Filmes Ação"}]"#;
    let cats = parse_xtream_categories(cats_json, ContentKind::Movie).unwrap();
    assert_eq!(cats[0].name, "Filmes Ação");

    let live_json = r#"[{"num":12,"name":"TV Cultura","stream_id":99,"stream_icon":"https://img/c.png","category_id":"10"}]"#;
    let live = parse_xtream_live(live_json, "http://iptv.local", "user", "pass", &cats).unwrap();
    assert_eq!(live[0].number, 12);
    assert_eq!(
        live[0].stream_url,
        "http://iptv.local/live/user/pass/99.m3u8"
    );

    let vod_json = r#"[{"name":"Filme Teste","stream_id":500,"stream_icon":"https://img/m.jpg","category_id":"10","container_extension":"mkv"}]"#;
    let vod = parse_xtream_vod(vod_json, "http://iptv.local", "user", "pass", &cats).unwrap();
    assert_eq!(
        vod[0].stream_url,
        "http://iptv.local/movie/user/pass/500.mkv"
    );

    assert!(parse_xtream_live("not-json", "http://x", "u", "p", &[]).is_err());
}

#[tokio::test]
#[ignore = "Needs a real account in XTREAM_TEST_URL, XTREAM_TEST_USERNAME and XTREAM_TEST_PASSWORD"]
async fn a_real_account_works_by_both_ways() {
    let account = |name: &str| std::env::var(name).unwrap_or_else(|_| panic!("set {name}"));
    let server = account("XTREAM_TEST_URL");
    let username = account("XTREAM_TEST_USERNAME");
    let password = account("XTREAM_TEST_PASSWORD");
    let api = format!("{server}/player_api.php?username={username}&password={password}");
    let client = smart_iptv_core::http_client::build_http_client();

    // 1. Test Xtream API (categories + live streams)
    let cats_json = smart_iptv_core::http_client::fetch_text_with_retry(
        &client,
        &format!("{api}&action=get_live_categories"),
        3,
    )
    .await
    .expect("fetch xtream live categories");
    let cats = parse_xtream_categories(&cats_json, ContentKind::Live).unwrap();
    assert!(!cats.is_empty(), "expected Xtream live categories");

    let live_json = smart_iptv_core::http_client::fetch_text_with_retry(
        &client,
        &format!("{api}&action=get_live_streams"),
        3,
    )
    .await
    .expect("fetch xtream live streams");
    let xtream_channels =
        parse_xtream_live(&live_json, &server, &username, &password, &cats).unwrap();
    assert!(!xtream_channels.is_empty(), "expected Xtream live channels");
    assert!(xtream_channels.iter().any(|c| c.logo_url.is_some()));

    // 2. Test M3U URL via GET (same server)
    let m3u_text = smart_iptv_core::http_client::fetch_text_with_retry(
        &client,
        &format!("{server}/playlist/{username}/{password}/m3u_plus"),
        3,
    )
    .await
    .expect("fetch m3u_plus playlist");
    let m3u_catalog = parse_m3u(&m3u_text);
    assert!(!m3u_catalog.channels.is_empty(), "expected M3U channels");
    assert!(!m3u_catalog.categories.is_empty(), "expected M3U categories");
}
