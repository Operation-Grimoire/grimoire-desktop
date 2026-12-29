//! Cache only the sidecar's loopback proxy. Never send a source request directly.
use reqwest::{Client, Url, redirect::Policy};
use std::{
    collections::VecDeque,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::OnceCell;

const LIMIT: usize = 8 * 1024 * 1024;
const ENTRIES: usize = 32;
type Entry = Arc<OnceCell<Arc<[u8]>>>;

pub struct CoverCache {
    endpoint: Url,
    client: Client,
    entries: Mutex<VecDeque<(String, Entry)>>,
}

impl CoverCache {
    /// Make a new cache when the engine generation changes.
    pub fn new(base: &str) -> Result<Self, String> {
        let mut endpoint = Url::parse(base).map_err(|e| e.to_string())?;
        if endpoint.scheme() != "http"
            || endpoint.host_str() != Some("127.0.0.1")
            || endpoint.port().is_none()
            || !endpoint.username().is_empty()
            || endpoint.password().is_some()
        {
            return Err("Expected loopback cover proxy".into());
        }
        endpoint.set_path("/cover");
        endpoint.set_query(None);
        endpoint.set_fragment(None);
        let client = Client::builder()
            .no_proxy()
            .redirect(Policy::none())
            .timeout(Duration::from_secs(20))
            .build()
            .map_err(|e| e.to_string())?;
        Ok(Self {
            endpoint,
            client,
            entries: Mutex::default(),
        })
    }
    pub fn clear(&self) {
        self.entries.lock().unwrap().clear();
    }
    pub async fn get(&self, raw: &str) -> Result<Arc<[u8]>, String> {
        let entry = {
            let mut entries = self.entries.lock().unwrap();
            let item = entries
                .iter()
                .position(|(k, _)| k == raw)
                .and_then(|i| entries.remove(i))
                .unwrap_or_else(|| (raw.to_owned(), Entry::default()));
            let cell = item.1.clone();
            entries.push_front(item);
            entries.truncate(ENTRIES);
            cell
        };
        entry.get_or_try_init(|| self.fetch(raw)).await.cloned()
    }
    async fn fetch(&self, raw: &str) -> Result<Arc<[u8]>, String> {
        let mut url = self.endpoint.clone();
        url.query_pairs_mut().append_pair("url", raw);
        let mut response = self
            .client
            .get(url)
            .send()
            .await
            .map_err(|e| e.without_url().to_string())?;
        if !response.status().is_success() {
            return Err(response.status().to_string());
        }
        let mut bytes = Vec::new();
        while let Some(chunk) = response
            .chunk()
            .await
            .map_err(|e| e.without_url().to_string())?
        {
            if bytes.len() + chunk.len() > LIMIT {
                return Err("Cover exceeds cache limit".into());
            }
            bytes.extend_from_slice(&chunk);
        }
        if bytes.is_empty() {
            return Err("Empty cover".into());
        }
        Ok(bytes.into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        io::{BufRead, BufReader, Write},
        net::TcpListener,
    };
    #[tokio::test]
    async fn encodes_and_coalesces_requests() {
        assert!(CoverCache::new("https://example.org:8080").is_err());
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let cache = CoverCache::new(&format!("http://{}", server.local_addr().unwrap())).unwrap();
        let task = std::thread::spawn(move || {
            let (mut stream, _) = server.accept().unwrap();
            let mut lines = BufReader::new(&stream).lines();
            assert_eq!(
                lines.next().unwrap().unwrap(),
                "GET /cover?url=a%26b%3Dc HTTP/1.1"
            );
            for line in lines {
                if line.unwrap().is_empty() {
                    break;
                }
            }
            stream
                .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabc")
                .unwrap();
        });
        let (a, b) = tokio::join!(cache.get("a&b=c"), cache.get("a&b=c"));
        let a = a.unwrap();
        assert_eq!(&*a, b"abc");
        assert!(Arc::ptr_eq(&a, &b.unwrap()));
        task.join().unwrap();
    }
}
