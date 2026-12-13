const EMBEDDED_CHANGELOG: &str = include_str!("../CHANGELOG.md");

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChangelogRelease {
    pub version: String,
    pub items: Vec<String>,
}

/// Parses the top-most release section (`## <version>`) and its bullet items from a changelog.
pub fn parse_latest_release(markdown: &str) -> Option<ChangelogRelease> {
    let mut current_version: Option<String> = None;
    let mut current_items: Vec<String> = Vec::new();

    for raw_line in markdown.lines() {
        let line = raw_line.trim();
        if let Some(heading) = line.strip_prefix("## ") {
            if let Some(ver) = current_version.take()
                && !current_items.is_empty()
            {
                return Some(ChangelogRelease {
                    version: ver,
                    items: current_items,
                });
            }
            let cleaned_ver = heading.trim().trim_start_matches(['v', 'V']).trim();
            if !cleaned_ver.is_empty() {
                current_version = Some(cleaned_ver.to_string());
                current_items.clear();
            }
            continue;
        }

        if current_version.is_some() {
            let bullet = line
                .strip_prefix("- ")
                .or_else(|| line.strip_prefix("* "))
                .map(str::trim)
                .filter(|s| !s.is_empty());
            if let Some(item) = bullet {
                current_items.push(item.to_string());
            }
        }
    }

    current_version.and_then(|version| {
        (!current_items.is_empty()).then_some(ChangelogRelease {
            version,
            items: current_items,
        })
    })
}

/// Returns the latest release notes embedded at compile time from `CHANGELOG.md`.
pub fn latest_embedded_release() -> Option<ChangelogRelease> {
    parse_latest_release(EMBEDDED_CHANGELOG)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_top_release_section_from_markdown() {
        let sample = r#"
# Novedades

## v0.4.0
- Primer cambio importante.
* Segundo cambio importante.

## 0.3.1
- Cambio anterior.
"#;
        let release = parse_latest_release(sample).expect("should parse latest release");
        assert_eq!(release.version, "0.4.0");
        assert_eq!(
            release.items,
            vec![
                "Primer cambio importante.".to_string(),
                "Segundo cambio importante.".to_string(),
            ]
        );
    }

    #[test]
    fn embedded_changelog_is_valid_and_non_empty() {
        let release = latest_embedded_release().expect("embedded CHANGELOG.md must have a release");
        assert!(!release.version.is_empty());
        assert!(!release.items.is_empty());
    }
}
