//! Pictures as an app hands them over: any two sizes, any bytes.

use vulti_ffi::{emergency_gallery_picture, EmergencyKey, HiddenPicture, VultiError};

/// The bytes must be the picture's: sides whose product with 4 passes 2^64
/// are not "no bytes at all".
#[test]
fn a_picture_whose_bytes_are_not_all_there_is_malformed() {
    let key = HiddenPicture::from_bytes(vec![7; 16]).expect("16 bytes");
    let short = emergency_gallery_picture(1, 200, 160);
    for (rgba, w, h) in [
        (vec![], 1u32 << 31, 1u32 << 31),
        (vec![], u32::MAX, u32::MAX),
        (vec![], 200, 160),
        (short[4..].to_vec(), 200, 160),
    ] {
        assert!(matches!(
            key.hide(rgba.clone(), w, h),
            Err(VultiError::Malformed { .. })
        ));
        assert!(matches!(
            EmergencyKey::from_picture(rgba, w, h),
            Err(VultiError::Malformed { .. })
        ));
    }
    // No picture, all there: no key, and no crash.
    assert!(EmergencyKey::from_picture(vec![], 0, 0).is_err());
    assert!(key.hide(vec![], 0, 0).is_err());
}
