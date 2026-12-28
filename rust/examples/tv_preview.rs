//! Serves the TV interface with a library file, to try it in a desktop browser:
//! `cargo run --example tv_preview -- library.tsv 18080`

use std::fs::File;
use std::io::BufReader;
use std::sync::Arc;

use smart_iptv_core::models::ParsedCatalog;
use smart_iptv_core::proxy::{start_server, AppState};
use smart_iptv_core::tv_library::TvLibrary;

#[tokio::main]
async fn main() {
    let mut arguments = std::env::args().skip(1);
    let library = arguments.next().expect("library file");
    let port = arguments.next().unwrap_or_else(|| "18080".into());
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let file = BufReader::new(File::open(library).expect("open library"));
    state.set_library(TvLibrary::from_reader(file));
    let (address, _) = start_server(&format!("127.0.0.1:{port}"), state).await.expect("start");
    println!("http://{address}/");
    std::future::pending::<()>().await;
}
