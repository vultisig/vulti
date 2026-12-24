//! File folders: a clean path, and older records that have none.

use vulti_core::blob::{folder_path, FileRef};

#[test]
fn folder_paths_come_out_clean() {
    assert_eq!(folder_path("  Taxes / /2025/"), "Taxes/2025");
    assert_eq!(folder_path("/"), "");
    assert_eq!(folder_path("../a/./b"), "a/b");
    assert_eq!(folder_path(""), "");
}

#[test]
fn a_file_without_a_folder_reads_and_writes_as_before() {
    let old = r#"{"label":"Tax","name":"t.pdf","mime":"","size":1,"blob":"b","key":"k"}"#;
    let f: FileRef = serde_json::from_str(old).unwrap();
    assert_eq!(f.folder, "");
    assert_eq!(serde_json::to_string(&f).unwrap(), old);

    let filed = FileRef {
        folder: "Taxes/2025".into(),
        ..f
    };
    let back: FileRef = serde_json::from_str(&serde_json::to_string(&filed).unwrap()).unwrap();
    assert_eq!(back.folder, "Taxes/2025");
}

#[test]
fn a_printed_file_reference_does_not_show_its_key() {
    let f = FileRef {
        label: "Tax".into(),
        key: "00c0ffee".repeat(8),
        ..FileRef::default()
    };
    let shown = format!("{f:?}");
    assert!(shown.contains("Tax") && !shown.contains("c0ffee"));
}
