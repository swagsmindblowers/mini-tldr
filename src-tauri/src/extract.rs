use crate::claude::Input;
use std::{io::{Cursor, Read}, path::Path};

/// Plain text, or a lone URL which is fetched and flattened to text.
pub async fn from_text(s: &str) -> Result<Input, String> {
    let s = s.trim();
    if s.is_empty() { return Err("Nothing to summarize.".into()); }
    if (s.starts_with("http://") || s.starts_with("https://")) && !s.contains(char::is_whitespace) {
        let html = reqwest::get(s).await.and_then(|r| r.error_for_status()).map_err(|e| e.to_string())?
            .bytes().await.map_err(|e| e.to_string())?;
        return html2text::from_read(&html[..], 100).map(Input::Text).map_err(|e| e.to_string());
    }
    Ok(Input::Text(s.into()))
}

pub fn from_path(p: &Path) -> Result<Input, String> {
    let bytes = std::fs::read(p).map_err(|e| e.to_string())?;
    match p.extension().and_then(|e| e.to_str()).unwrap_or("").to_lowercase().as_str() {
        "pdf" => Ok(Input::Pdf(bytes)),
        "png" | "jpg" | "jpeg" => Ok(Input::Image(bytes)),
        "docx" => docx_text(&bytes).map(Input::Text),
        "html" | "htm" => html2text::from_read(&bytes[..], 100).map(Input::Text).map_err(|e| e.to_string()),
        _ => String::from_utf8(bytes).map(Input::Text).map_err(|_| "Unsupported file type.".to_string()),
    }
}

pub fn docx_text(bytes: &[u8]) -> Result<String, String> {
    let mut z = zip::ZipArchive::new(Cursor::new(bytes)).map_err(|e| e.to_string())?;
    let mut xml = String::new();
    z.by_name("word/document.xml").map_err(|e| e.to_string())?.read_to_string(&mut xml).map_err(|e| e.to_string())?;
    let (mut out, mut in_tag) = (String::new(), false);
    for (i, c) in xml.char_indices() {
        match c {
            '<' => { in_tag = true; if xml[i..].starts_with("</w:p>") { out.push('\n'); } }
            '>' => in_tag = false,
            _ if !in_tag => out.push(c),
            _ => {}
        }
    }
    Ok(out.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    #[test] fn docx_paragraphs() {
        let mut buf = Cursor::new(Vec::new());
        { let mut w = zip::ZipWriter::new(&mut buf);
          w.start_file("word/document.xml", zip::write::SimpleFileOptions::default()).unwrap();
          w.write_all(b"<w:p><w:r><w:t>Hello &amp; bye</w:t></w:r></w:p><w:p><w:t>Two</w:t></w:p>").unwrap();
          w.finish().unwrap(); }
        assert_eq!(docx_text(buf.get_ref()).unwrap(), "Hello & bye\nTwo\n");
    }
    #[test] fn routes_by_extension() {
        let d = std::env::temp_dir();
        let (p, t) = (d.join("skim_t.pdf"), d.join("skim_t.txt"));
        std::fs::write(&p, b"%PDF").unwrap(); std::fs::write(&t, "plain").unwrap();
        assert!(matches!(from_path(&p), Ok(Input::Pdf(_))));
        assert!(matches!(from_path(&t), Ok(Input::Text(s)) if s == "plain"));
    }
    #[tokio::test] async fn empty_text_rejected() { assert!(from_text("  ").await.is_err()); }
}
