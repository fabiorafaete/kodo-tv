//! What becomes of the lists that providers send.

use smart_iptv_core::models::{ContentKind, ParsedCatalog};
use smart_iptv_core::parser::{parse_m3u, parse_xtream_categories, parse_xtream_live, parse_xtream_vod, write_catalog_delta_tsv};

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

#[test]
fn channels_reach_the_app_by_the_name_the_guide_gives_them() {
    let live = parse_xtream_live(
        r#"[{"name":"A&E HD","stream_id":293,"epg_channel_id":"AE.br"},
            {"name":"A&E SD","stream_id":294,"epg_channel_id":"AE.br"},
            {"name":24,"stream_id":295,"epg_channel_id":null}]"#,
        "http://iptv.local", "u", "p", &[],
    )
    .unwrap();
    let catalog = ParsedCatalog { categories: vec![], channels: live, movies: vec![], series: vec![] };
    let dir = std::env::temp_dir().join(format!("kodo_guide_{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let (manifest, out) = (dir.join("m"), dir.join("o"));
    write_catalog_delta_tsv(&catalog, "http://iptv.local", "u", "p", manifest.to_str().unwrap(), out.to_str().unwrap()).unwrap();
    let text = std::fs::read_to_string(&out).unwrap();

    // Who already has the list gets a guide that changed, and nothing when nothing did.
    let sync = |catalog: &ParsedCatalog| {
        write_catalog_delta_tsv(catalog, "http://iptv.local", "u", "p", manifest.to_str().unwrap(), out.to_str().unwrap()).unwrap();
        std::fs::read_to_string(&out).unwrap().lines().count()
    };
    assert_eq!(sync(&catalog), 0);
    let mut renamed = catalog.clone();
    renamed.channels[0].epg_id = Some("AE.us".to_string());
    assert_eq!(sync(&renamed), 1);
    std::fs::remove_dir_all(&dir).unwrap();
    let ends: Vec<_> = text.lines().map(|l| l.split('\t').collect::<Vec<_>>()).map(|p| (p[3].to_string(), p[6].to_string())).collect();
    let wanted = [("A&E HD", "AE.br"), ("A&E SD", "AE.br"), ("24", "")];
    assert_eq!(ends, wanted.map(|(name, guide)| (name.to_string(), guide.to_string())));
}

#[test]
fn names_made_of_digits_are_kept() {
    let cats = parse_xtream_categories(r#"[{"category_id":1,"category_name":2024}]"#, ContentKind::Movie).unwrap();
    let vod = parse_xtream_vod(r#"[{"name":1917,"stream_id":5,"category_id":1}]"#, "http://h", "u", "p", &cats).unwrap();
    assert_eq!((vod[0].name.as_str(), vod[0].category_name.as_str()), ("1917", "2024"));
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
