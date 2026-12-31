const EMBEDDED_CHANGELOG: &str = include_str!("../CHANGELOG.md");

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChangelogVersionSection {
    pub version: String,
    pub items: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChangelogRelease {
    pub version: String,
    pub sections: Vec<ChangelogVersionSection>,
}

fn version_minor_series(version: &str) -> Option<(u64, u64)> {
    let core = version
        .trim()
        .trim_start_matches(['v', 'V'])
        .split(['-', '+'])
        .next()?;
    let mut parts = core.split('.');
    let major = parts.next()?.parse::<u64>().ok()?;
    let minor = parts.next()?.parse::<u64>().ok()?;
    Some((major, minor))
}

fn parse_all_sections(markdown: &str) -> Vec<ChangelogVersionSection> {
    let mut sections: Vec<ChangelogVersionSection> = Vec::new();
    let mut current_version: Option<String> = None;
    let mut current_items: Vec<String> = Vec::new();

    for raw_line in markdown.lines() {
        let line = raw_line.trim();
        if let Some(heading) = line.strip_prefix("## ") {
            if let Some(ver) = current_version.take()
                && !current_items.is_empty()
            {
                sections.push(ChangelogVersionSection {
                    version: ver,
                    items: std::mem::take(&mut current_items),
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

    if let Some(version) = current_version
        && !current_items.is_empty()
    {
        sections.push(ChangelogVersionSection {
            version,
            items: current_items,
        });
    }

    sections
}

/// Parses the latest release along with all preceding patch releases sharing the same
/// `major.minor` series (e.g. `0.5.10` down to `0.5.0`, stopping before `0.4.x`).
pub fn parse_latest_release(markdown: &str) -> Option<ChangelogRelease> {
    let all = parse_all_sections(markdown);
    let first = all.first()?;
    let latest_version = first.version.clone();
    let target_series = version_minor_series(&latest_version);

    let sections: Vec<ChangelogVersionSection> = match target_series {
        Some(series) => all
            .into_iter()
            .filter(|sec| version_minor_series(&sec.version) == Some(series))
            .collect(),
        None => vec![first.clone()],
    };

    (!sections.is_empty()).then_some(ChangelogRelease {
        version: latest_version,
        sections,
    })
}

/// Returns the latest release notes (grouped by current `major.minor` series) embedded at compile time.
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
        assert_eq!(release.sections.len(), 1);
        assert_eq!(release.sections[0].version, "0.4.0");
        assert_eq!(
            release.sections[0].items,
            vec![
                "Primer cambio importante.".to_string(),
                "Segundo cambio importante.".to_string(),
            ]
        );
    }

    #[test]
    fn groups_all_patch_releases_in_current_minor_series() {
        let sample = r#"
# Novedades

## 0.5.10
- Mejora diez.

## 0.5.1
- Fix uno.

## 0.5.0
- Gran actualización 0.5.

## 0.4.9
- Cambio viejo que no debe aparecer.
"#;
        let release = parse_latest_release(sample).expect("should parse 0.5.x series");
        assert_eq!(release.version, "0.5.10");
        let versions: Vec<&str> = release
            .sections
            .iter()
            .map(|s| s.version.as_str())
            .collect();
        assert_eq!(versions, vec!["0.5.10", "0.5.1", "0.5.0"]);

        let next_minor = r#"
# Novedades

## 0.6.0
- Nueva gran actualización 0.6.

## 0.5.10
- Ya no se muestra en 0.6.
"#;
        let rel_06 = parse_latest_release(next_minor).expect("should parse 0.6.0");
        assert_eq!(rel_06.version, "0.6.0");
        assert_eq!(rel_06.sections.len(), 1);
        assert_eq!(rel_06.sections[0].version, "0.6.0");
    }

    #[test]
    fn embedded_changelog_is_valid_and_non_empty() {
        let release = latest_embedded_release().expect("embedded CHANGELOG.md must have a release");
        assert!(!release.version.is_empty());
        assert!(!release.sections.is_empty());
        assert!(release.sections.iter().all(|s| !s.items.is_empty()));
    }

    #[test]
    fn handles_empty_and_malformed_changelog_inputs() {
        assert_eq!(parse_latest_release(""), None);
        assert_eq!(parse_latest_release("# Novedades\n\nSin secciones."), None);
        assert_eq!(parse_latest_release("## 1.0.0\n\nSin viñetas"), None);

        let with_empty_top = "\
## 2.0.0
Solo texto plano

## V1.2.3-beta.1
- Primer item
* Segundo item
";
        let rel = parse_latest_release(with_empty_top).expect("should skip empty section");
        assert_eq!(rel.version, "1.2.3-beta.1");
        assert_eq!(rel.sections.len(), 1);
        assert_eq!(rel.sections[0].items, vec!["Primer item", "Segundo item"]);
    }
}
