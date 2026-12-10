use base64::{Engine, engine::general_purpose::STANDARD as B64};
use futures_util::StreamExt;
use serde_json::{Value, json};

pub enum Input { Text(String), Image(Vec<u8>), Pdf(Vec<u8>) }

pub const DEFAULT_MODEL: &str = "claude-haiku-5-5";
const MAX_CHARS: usize = 100_000;
const SYSTEM: &str = "You are a minimalist TL;DR engine. Ignore navigation, ads, cookie banners and other page noise. \
Reply in exactly this plain-text format, nothing else:\n\
TL;DR: <one sentence>\n- <key point>\n- <key point> (at most 5 bullets)\n\
Verdict: <Read it | Skim it | Skip it> - <short reason>";

/// Keep head and tail of oversized text so the start and the conclusion survive.
pub fn truncate(s: &str) -> String {
    if s.chars().count() <= MAX_CHARS { return s.to_string(); }
    let head: String = s.chars().take(MAX_CHARS * 7 / 10).collect();
    let tail: String = s.chars().rev().take(MAX_CHARS * 3 / 10).collect::<Vec<_>>().into_iter().rev().collect();
    format!("{head}\n\n[... middle omitted ...]\n\n{tail}")
}

pub fn build_body(model: &str, input: &Input) -> Value {
    let block = match input {
        Input::Text(t) => json!({"type":"text","text": truncate(t)}),
        Input::Image(b) => {
            let mt = if b.starts_with(&[0x89, b'P', b'N', b'G']) { "image/png" } else { "image/jpeg" };
            json!({"type":"image","source":{"type":"base64","media_type":mt,"data":B64.encode(b)}})
        }
        Input::Pdf(b) => json!({"type":"document","source":{"type":"base64","media_type":"application/pdf","data":B64.encode(b)}}),
    };
    json!({"model":model,"max_tokens":600,"stream":true,"system":SYSTEM,
           "messages":[{"role":"user","content":[block]}]})
}

pub async fn stream(key: &str, model: &str, input: &Input, mut on_chunk: impl FnMut(&str)) -> Result<(), String> {
    let res = reqwest::Client::new().post("https://api.anthropic.com/v1/messages")
        .header("x-api-key", key).header("anthropic-version", "2023-06-01")
        .json(&build_body(model, input)).send().await.map_err(|e| e.to_string())?;
    if !res.status().is_success() {
        return Err(format!("API {}: {}", res.status(), res.text().await.unwrap_or_default()));
    }
    let (mut buf, mut s) = (String::new(), res.bytes_stream());
    while let Some(c) = s.next().await {
        buf.push_str(&String::from_utf8_lossy(&c.map_err(|e| e.to_string())?));
        while let Some(i) = buf.find('\n') {
            let line: String = buf.drain(..=i).collect();
            let Some(d) = line.trim().strip_prefix("data:") else { continue };
            let Ok(v) = serde_json::from_str::<Value>(d.trim()) else { continue };
            match v["type"].as_str() {
                Some("content_block_delta") => if let Some(t) = v["delta"]["text"].as_str() { on_chunk(t) },
                Some("error") => return Err(v["error"]["message"].as_str().unwrap_or("API error").into()),
                _ => {}
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn short_text_untouched() { assert_eq!(truncate("hi"), "hi"); }
    #[test] fn long_text_keeps_head_and_tail() {
        let s = format!("START{}END", "x".repeat(200_000));
        let t = truncate(&s);
        assert!(t.starts_with("START") && t.ends_with("END") && t.contains("middle omitted") && t.len() < 101_000);
    }
    #[test] fn body_shapes() {
        let b = build_body("m", &Input::Pdf(vec![1]));
        assert_eq!(b["messages"][0]["content"][0]["type"], "document");
        let b = build_body("m", &Input::Image(vec![0x89, b'P', b'N', b'G']));
        assert_eq!(b["messages"][0]["content"][0]["source"]["media_type"], "image/png");
    }
}
