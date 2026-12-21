#[unsafe(no_mangle)]
extern "C" fn wg_stock_in_square_v1(x: i32, z: i32, dx: i32, dz: i32) -> u64 {
    let x = u64::from(x.wrapping_add(dx) as u32);
    let z = u64::from(z.wrapping_add(dz) as u32);
    (x << 32) | z
}

#[test]
fn stock_in_square_preserves_independent_signed_wrap() {
    let coords = |x, z, dx, dz| {
        let out = wg_stock_in_square_v1(x, z, dx, dz);
        ((out >> 32) as i32, out as i32)
    };
    assert_eq!(coords(-17, -32, 15, 0), (-2, -32));
    assert_eq!(coords(i32::MAX, i32::MAX - 5, 1, 15), (i32::MIN, i32::MIN + 9));
    assert_eq!(coords(0, 0, i32::MIN, i32::MAX), (i32::MIN, i32::MAX));
}
