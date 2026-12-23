//! Parallel Baseline-DCT (4:4:4) JPEG encoder using ITU-T T.81 restart intervals (`DRI` / `RSTn`).
//!
//! Quantises linear/display `[f32; 3]` (`Scalar`) RGB channels directly from [`ImageBuf`] using
//! round-half-to-even without allocating an intermediate `Vec<u8>`, converts RGB → YCbCr in fixed
//! point, and encodes 8-pixel-tall MCU strip groups across `rayon` threads. Matches the tables,
//! subsampling (4:4:4), EXIF `APP1`, and ICC `APP2` chunks of `image::codecs::jpeg::JpegEncoder`.

use std::io::{self, Write};

use anyhow::{Result, anyhow, bail, ensure};
use rayon::prelude::*;
use spektrafilm_math::image::ImageBuf;

const MARKER_SOF0: u8 = 0xC0;
const MARKER_DHT: u8 = 0xC4;
const MARKER_SOI: u8 = 0xD8;
const MARKER_EOI: u8 = 0xD9;
const MARKER_SOS: u8 = 0xDA;
const MARKER_DQT: u8 = 0xDB;
const MARKER_DRI: u8 = 0xDD;
const MARKER_APP0: u8 = 0xE0;
const MARKER_APP1: u8 = 0xE1;
const MARKER_APP2: u8 = 0xE2;

// ITU-T T.81 Table K.1 (luma) & K.2 (chroma).
#[rustfmt::skip]
const STD_LUMA_QTABLE: [u8; 64] = [
    16, 11, 10, 16,  24,  40,  51,  61,
    12, 12, 14, 19,  26,  58,  60,  55,
    14, 13, 16, 24,  40,  57,  69,  56,
    14, 17, 22, 29,  51,  87,  80,  62,
    18, 22, 37, 56,  68, 109, 103,  77,
    24, 35, 55, 64,  81, 104, 113,  92,
    49, 64, 78, 87, 103, 121, 120, 101,
    72, 92, 95, 98, 112, 100, 103,  99,
];

#[rustfmt::skip]
const STD_CHROMA_QTABLE: [u8; 64] = [
    17, 18, 24, 47, 99, 99, 99, 99,
    18, 21, 26, 66, 99, 99, 99, 99,
    24, 26, 56, 99, 99, 99, 99, 99,
    47, 66, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
];

// ITU-T T.81 Table K.3..K.6 standard Huffman tables.
const STD_LUMA_DC_CODE_LENGTHS: [u8; 16] = [
    0x00, 0x01, 0x05, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
];
const STD_LUMA_DC_VALUES: [u8; 12] = [0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B];

const STD_CHROMA_DC_CODE_LENGTHS: [u8; 16] = [
    0x00, 0x03, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00,
];
const STD_CHROMA_DC_VALUES: [u8; 12] = [0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B];

const STD_LUMA_AC_CODE_LENGTHS: [u8; 16] = [
    0x00, 0x02, 0x01, 0x03, 0x03, 0x02, 0x04, 0x03, 0x05, 0x05, 0x04, 0x04, 0x00, 0x00, 0x01, 0x7D,
];
#[rustfmt::skip]
const STD_LUMA_AC_VALUES: [u8; 162] = [
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xA1, 0x08, 0x23, 0x42, 0xB1, 0xC1, 0x15, 0x52, 0xD1, 0xF0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0A, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2A, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5, 0xA6, 0xA7,
    0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3, 0xC4, 0xC5,
    0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA, 0xE1, 0xE2,
    0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xF1, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
    0xF9, 0xFA,
];

const STD_CHROMA_AC_CODE_LENGTHS: [u8; 16] = [
    0x00, 0x02, 0x01, 0x02, 0x04, 0x04, 0x03, 0x04, 0x07, 0x05, 0x04, 0x04, 0x00, 0x01, 0x02, 0x77,
];
#[rustfmt::skip]
const STD_CHROMA_AC_VALUES: [u8; 162] = [
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xA1, 0xB1, 0xC1, 0x09, 0x23, 0x33, 0x52, 0xF0,
    0x15, 0x62, 0x72, 0xD1, 0x0A, 0x16, 0x24, 0x34, 0xE1, 0x25, 0xF1, 0x17, 0x18, 0x19, 0x1A, 0x26,
    0x27, 0x28, 0x29, 0x2A, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5,
    0xA6, 0xA7, 0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3,
    0xC4, 0xC5, 0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA,
    0xE2, 0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
    0xF9, 0xFA,
];

#[rustfmt::skip]
const UNZIGZAG: [u8; 64] = [
     0,  1,  8, 16,  9,  2,  3, 10,
    17, 24, 32, 25, 18, 11,  4,  5,
    12, 19, 26, 33, 40, 48, 41, 34,
    27, 20, 13,  6,  7, 14, 21, 28,
    35, 42, 49, 56, 57, 50, 43, 36,
    29, 22, 15, 23, 30, 37, 44, 51,
    58, 59, 52, 45, 38, 31, 39, 46,
    53, 60, 61, 54, 47, 55, 62, 63,
];

const fn build_huff_lut(bits: &[u8; 16], huffval: &[u8]) -> [(u8, u16); 256] {
    let mut huffsize = [0u8; 256];
    let mut huffcode = [0u16; 256];
    let mut k = 0usize;
    let mut i = 0u8;
    while i < 16 {
        let mut j = 0u8;
        while j < bits[i as usize] {
            huffsize[k] = i + 1;
            k += 1;
            j += 1;
        }
        i += 1;
    }
    huffsize[k] = 0;

    k = 0;
    let mut code = 0u16;
    let mut size = huffsize[0];
    while huffsize[k] != 0 {
        huffcode[k] = code;
        code += 1;
        k += 1;
        if huffsize[k] == size {
            continue;
        }
        let diff = huffsize[k].wrapping_sub(size);
        code = if diff < 16 { code << diff as usize } else { 0 };
        size = size.wrapping_add(diff);
    }

    let mut lut = [(17u8, 0u16); 256];
    let mut idx = 0usize;
    while idx < huffval.len() {
        lut[huffval[idx] as usize] = (huffsize[idx], huffcode[idx]);
        idx += 1;
    }
    lut
}

static LUMA_DC_LUT: [(u8, u16); 256] = build_huff_lut(&STD_LUMA_DC_CODE_LENGTHS, &STD_LUMA_DC_VALUES);
static CHROMA_DC_LUT: [(u8, u16); 256] =
    build_huff_lut(&STD_CHROMA_DC_CODE_LENGTHS, &STD_CHROMA_DC_VALUES);
static LUMA_AC_LUT: [(u8, u16); 256] = build_huff_lut(&STD_LUMA_AC_CODE_LENGTHS, &STD_LUMA_AC_VALUES);
static CHROMA_AC_LUT: [(u8, u16); 256] =
    build_huff_lut(&STD_CHROMA_AC_CODE_LENGTHS, &STD_CHROMA_AC_VALUES);

const CONST_BITS: i32 = 13;
const PASS1_BITS: i32 = 2;
const FIX_0_298631336: i32 = 2446;
const FIX_0_390180644: i32 = 3196;
const FIX_0_541196100: i32 = 4433;
const FIX_0_765366865: i32 = 6270;
const FIX_0_899976223: i32 = 7373;
const FIX_1_175875602: i32 = 9633;
const FIX_1_501321110: i32 = 12_299;
const FIX_1_847759065: i32 = 15_137;
const FIX_1_961570560: i32 = 16_069;
const FIX_2_053119869: i32 = 16_819;
const FIX_2_562915447: i32 = 20_995;
const FIX_3_072711026: i32 = 25_172;

#[inline(always)]
fn fdct(samples: &[u8; 64], coeffs: &mut [i32; 64]) {
    for y in 0..8 {
        let y0 = y * 8;
        let t0 = i32::from(samples[y0]) + i32::from(samples[y0 + 7]);
        let t1 = i32::from(samples[y0 + 1]) + i32::from(samples[y0 + 6]);
        let t2 = i32::from(samples[y0 + 2]) + i32::from(samples[y0 + 5]);
        let t3 = i32::from(samples[y0 + 3]) + i32::from(samples[y0 + 4]);

        let t10 = t0 + t3;
        let t12 = t0 - t3;
        let t11 = t1 + t2;
        let t13 = t1 - t2;

        let t0 = i32::from(samples[y0]) - i32::from(samples[y0 + 7]);
        let t1 = i32::from(samples[y0 + 1]) - i32::from(samples[y0 + 6]);
        let t2 = i32::from(samples[y0 + 2]) - i32::from(samples[y0 + 5]);
        let t3 = i32::from(samples[y0 + 3]) - i32::from(samples[y0 + 4]);

        coeffs[y0] = (t10 + t11 - 8 * 128) << PASS1_BITS as usize;
        coeffs[y0 + 4] = (t10 - t11) << PASS1_BITS as usize;

        let z1 = (t12 + t13) * FIX_0_541196100 + (1 << (CONST_BITS - PASS1_BITS - 1) as usize);
        coeffs[y0 + 2] = (z1 + t12 * FIX_0_765366865) >> (CONST_BITS - PASS1_BITS) as usize;
        coeffs[y0 + 6] = (z1 - t13 * FIX_1_847759065) >> (CONST_BITS - PASS1_BITS) as usize;

        let t12 = t0 + t2;
        let t13 = t1 + t3;
        let z1 = (t12 + t13) * FIX_1_175875602 + (1 << (CONST_BITS - PASS1_BITS - 1) as usize);
        let mut t12 = t12 * (-FIX_0_390180644);
        let mut t13 = t13 * (-FIX_1_961570560);
        t12 += z1;
        t13 += z1;

        let z1 = (t0 + t3) * (-FIX_0_899976223);
        let t0 = t0 * FIX_1_501321110 + z1 + t12;
        let t3 = t3 * FIX_0_298631336 + z1 + t13;

        let z1 = (t1 + t2) * (-FIX_2_562915447);
        let t1 = t1 * FIX_3_072711026 + z1 + t13;
        let t2 = t2 * FIX_2_053119869 + z1 + t12;

        coeffs[y0 + 1] = t0 >> (CONST_BITS - PASS1_BITS) as usize;
        coeffs[y0 + 3] = t1 >> (CONST_BITS - PASS1_BITS) as usize;
        coeffs[y0 + 5] = t2 >> (CONST_BITS - PASS1_BITS) as usize;
        coeffs[y0 + 7] = t3 >> (CONST_BITS - PASS1_BITS) as usize;
    }

    for x in (0..8).rev() {
        let t0 = coeffs[x] + coeffs[x + 8 * 7];
        let t1 = coeffs[x + 8] + coeffs[x + 8 * 6];
        let t2 = coeffs[x + 8 * 2] + coeffs[x + 8 * 5];
        let t3 = coeffs[x + 8 * 3] + coeffs[x + 8 * 4];

        let t10 = t0 + t3 + (1 << (PASS1_BITS - 1) as usize);
        let t12 = t0 - t3;
        let t11 = t1 + t2;
        let t13 = t1 - t2;

        let t0 = coeffs[x] - coeffs[x + 8 * 7];
        let t1 = coeffs[x + 8] - coeffs[x + 8 * 6];
        let t2 = coeffs[x + 8 * 2] - coeffs[x + 8 * 5];
        let t3 = coeffs[x + 8 * 3] - coeffs[x + 8 * 4];

        coeffs[x] = (t10 + t11) >> PASS1_BITS as usize;
        coeffs[x + 8 * 4] = (t10 - t11) >> PASS1_BITS as usize;

        let z1 = (t12 + t13) * FIX_0_541196100 + (1 << (CONST_BITS + PASS1_BITS - 1) as usize);
        coeffs[x + 8 * 2] = (z1 + t12 * FIX_0_765366865) >> (CONST_BITS + PASS1_BITS) as usize;
        coeffs[x + 8 * 6] = (z1 - t13 * FIX_1_847759065) >> (CONST_BITS + PASS1_BITS) as usize;

        let t12 = t0 + t2;
        let t13 = t1 + t3;
        let z1 = (t12 + t13) * FIX_1_175875602 + (1 << (CONST_BITS + PASS1_BITS - 1) as usize);
        let mut t12 = t12 * (-FIX_0_390180644);
        let mut t13 = t13 * (-FIX_1_961570560);
        t12 += z1;
        t13 += z1;

        let z1 = (t0 + t3) * (-FIX_0_899976223);
        let t0 = t0 * FIX_1_501321110 + z1 + t12;
        let t3 = t3 * FIX_0_298631336 + z1 + t13;

        let z1 = (t1 + t2) * (-FIX_2_562915447);
        let t1 = t1 * FIX_3_072711026 + z1 + t13;
        let t2 = t2 * FIX_2_053119869 + z1 + t12;

        coeffs[x + 8] = t0 >> (CONST_BITS + PASS1_BITS) as usize;
        coeffs[x + 8 * 3] = t1 >> (CONST_BITS + PASS1_BITS) as usize;
        coeffs[x + 8 * 5] = t2 >> (CONST_BITS + PASS1_BITS) as usize;
        coeffs[x + 8 * 7] = t3 >> (CONST_BITS + PASS1_BITS) as usize;
    }
}

#[inline(always)]
fn rgb_to_ycbcr(r: u8, g: u8, b: u8) -> (u8, u8, u8) {
    const C_YR: i32 = 19595;
    const C_YG: i32 = 38469;
    const C_YB: i32 = 7471;
    const Y_ROUND: i32 = (1 << 15) - 1;
    const C_UR: i32 = 11059;
    const C_UG: i32 = 21709;
    const C_UB: i32 = 32768;
    const UV_BIAS_ROUND: i32 = (128 * (1 << 16)) + ((1 << 15) - 1);
    const C_VG: i32 = 27439;
    const C_VB: i32 = 5329;

    let r = i32::from(r);
    let g = i32::from(g);
    let b = i32::from(b);
    let y = (C_YR * r + C_YG * g + C_YB * b + Y_ROUND) >> 16;
    let cb = (-C_UR * r - C_UG * g + C_UB * b + UV_BIAS_ROUND) >> 16;
    let cr = (C_UB * r - C_VG * g - C_VB * b + UV_BIAS_ROUND) >> 16;
    (y as u8, cb as u8, cr as u8)
}

#[inline(always)]
fn quant_channel(v: spektrafilm_math::precision::Scalar) -> u8 {
    (v.clamp(0.0, 1.0) * 255.0).round_ties_even() as u8
}

#[inline(always)]
fn encode_coefficient(coefficient: i32) -> (u8, u16) {
    let mag = coefficient.unsigned_abs();
    if mag == 0 {
        return (0, 0);
    }
    let num_bits = (32 - mag.leading_zeros()) as u8;
    let mask = (1u32 << num_bits) - 1;
    let val = if coefficient < 0 {
        ((coefficient - 1) as u32 & mask) as u16
    } else {
        (coefficient as u32 & mask) as u16
    };
    (num_bits, val)
}

struct ChunkBitWriter {
    buf: Vec<u8>,
    acc: u64,
    nbits: u32,
}

impl ChunkBitWriter {
    fn with_capacity(cap: usize) -> Self {
        Self { buf: Vec::with_capacity(cap), acc: 0, nbits: 0 }
    }

    #[inline(always)]
    fn write_bits(&mut self, bits: u16, size: u8) {
        if size == 0 {
            return;
        }
        let s = u32::from(size);
        self.nbits += s;
        self.acc |= u64::from(bits) << (64 - self.nbits);
        while self.nbits >= 8 {
            let byte = (self.acc >> 56) as u8;
            self.buf.push(byte);
            if byte == 0xFF {
                self.buf.push(0x00);
            }
            self.nbits -= 8;
            self.acc <<= 8;
        }
    }

    #[inline(always)]
    fn write_huff_and_bits(&mut self, symbol: u8, table: &[(u8, u16); 256], val: u16, val_bits: u8) {
        let (h_len, h_code) = table[symbol as usize];
        let total = u32::from(h_len) + u32::from(val_bits);
        let packed = (u64::from(h_code) << u32::from(val_bits)) | u64::from(val);
        self.nbits += total;
        self.acc |= packed << (64 - self.nbits);
        while self.nbits >= 8 {
            let byte = (self.acc >> 56) as u8;
            self.buf.push(byte);
            if byte == 0xFF {
                self.buf.push(0x00);
            }
            self.nbits -= 8;
            self.acc <<= 8;
        }
    }

    fn finish_with_restart(&mut self, restart_marker: Option<u8>) {
        let rem = self.nbits & 7;
        if rem != 0 {
            let pad_bits = (8 - rem) as u8;
            self.write_bits((1u16 << pad_bits) - 1, pad_bits);
        }
        if let Some(rst_idx) = restart_marker {
            self.buf.push(0xFF);
            self.buf.push(0xD0 + (rst_idx & 7));
        }
    }

    fn write_block(
        &mut self,
        block: &[i32; 64],
        prev_dc: i32,
        dc_table: &[(u8, u16); 256],
        ac_table: &[(u8, u16); 256],
    ) -> i32 {
        let dc_val = block[0];
        let (dc_size, dc_bits) = encode_coefficient(dc_val - prev_dc);
        self.write_huff_and_bits(dc_size, dc_table, dc_bits, dc_size);

        let mut zero_run = 0u8;
        for &k in &UNZIGZAG[1..] {
            let c = block[k as usize];
            if c == 0 {
                zero_run += 1;
            } else {
                while zero_run > 15 {
                    let (len, code) = ac_table[0xF0];
                    self.write_bits(code, len);
                    zero_run -= 16;
                }
                let (ac_size, ac_bits) = encode_coefficient(c);
                let symbol = (zero_run << 4) | ac_size;
                self.write_huff_and_bits(symbol, ac_table, ac_bits, ac_size);
                zero_run = 0;
            }
        }
        if block[UNZIGZAG[63] as usize] == 0 {
            let (eob_len, eob_code) = ac_table[0x00];
            self.write_bits(eob_code, eob_len);
        }
        dc_val
    }
}

fn scaled_q_tables(quality: u8) -> ([[u8; 64]; 2], [[f32; 64]; 2]) {
    let q = u32::from(quality.clamp(1, 100));
    let scale = if q < 50 { 5000 / q } else { 200 - q * 2 };
    let mut tables = [STD_LUMA_QTABLE, STD_CHROMA_QTABLE];
    let mut inv = [[0f32; 64]; 2];
    for (ti, t) in tables.iter_mut().enumerate() {
        for (i, v) in t.iter_mut().enumerate() {
            let s = ((u32::from(*v) * scale + 50) / 100).clamp(1, 255) as u8;
            *v = s;
            inv[ti][i] = 1.0f32 / f32::from(s);
        }
    }
    (tables, inv)
}

fn write_segment<W: Write>(w: &mut W, marker: u8, data: &[u8]) -> io::Result<()> {
    let seg_len = u16::try_from(data.len() + 2)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "JPEG segment > 64 KiB"))?;
    w.write_all(&[0xFF, marker])?;
    w.write_all(&seg_len.to_be_bytes())?;
    w.write_all(data)
}

fn write_icc_segments<W: Write>(w: &mut W, icc: &[u8]) -> Result<()> {
    if icc.is_empty() {
        return Ok(());
    }
    const MAX_CHUNK: usize = 65533 - 14;
    const MAX_CHUNKS: usize = 255;
    ensure!(icc.len() <= MAX_CHUNK * MAX_CHUNKS, "ICC profile too large");
    let chunks: Vec<&[u8]> = icc.chunks(MAX_CHUNK).collect();
    let num_chunks = chunks.len() as u8;
    let mut seg = Vec::with_capacity(MAX_CHUNK + 14);
    for (i, chunk) in chunks.into_iter().enumerate() {
        seg.clear();
        seg.extend_from_slice(b"ICC_PROFILE\0");
        seg.push((i + 1) as u8);
        seg.push(num_chunks);
        seg.extend_from_slice(chunk);
        write_segment(w, MARKER_APP2, &seg)?;
    }
    Ok(())
}

/// Encodes `img` (`Rgb` linear/display floats in `ImageBuf`) as a Baseline-DCT 4:4:4 JPEG directly
/// into `writer`, embedding optional EXIF `exif_blob` and ICC profile `icc`.
pub fn encode_image_jpeg<W: Write>(
    img: &ImageBuf,
    writer: &mut W,
    quality: u8,
    exif_blob: Vec<u8>,
    icc: Vec<u8>,
) -> Result<()> {
    let width = u16::try_from(img.width)
        .ok()
        .filter(|&w| w > 0)
        .ok_or_else(|| anyhow!("Invalid JPEG width {}", img.width))?;
    let height = u16::try_from(img.height)
        .ok()
        .filter(|&h| h > 0)
        .ok_or_else(|| anyhow!("Invalid JPEG height {}", img.height))?;
    let w = img.width as usize;
    let h = img.height as usize;
    if img.data.len() != w * h * 3 {
        bail!("Invalid ImageBuf size {} for {}x{}", img.data.len(), w, h);
    }

    let (q_tables, inv_q) = scaled_q_tables(quality);

    // Header
    writer.write_all(&[0xFF, MARKER_SOI])?;
    // APP0 JFIF 1.02 (300 DPI, matching save::EXPORT_DPI)
    write_segment(writer, MARKER_APP0, b"JFIF\0\x01\x02\x01\x01\x2C\x01\x2C\x00\x00")?;
    if !exif_blob.is_empty() {
        ensure!(exif_blob.len() + 6 + 2 <= 65535, "EXIF metadata exceeds JPEG APP1 limit");
        let mut app1 = Vec::with_capacity(6 + exif_blob.len());
        app1.extend_from_slice(b"Exif\0\0");
        app1.extend_from_slice(&exif_blob);
        write_segment(writer, MARKER_APP1, &app1)?;
    }
    write_icc_segments(writer, &icc)?;

    let mcus_x = (w + 7) / 8;
    let mcus_y = (h + 7) / 8;
    // Choose strip size in MCU rows so restart interval fits in u16 while giving plenty of parallel
    // chunks for rayon load balancing.
    let target_strips = (rayon::current_num_threads() * 4).clamp(1, mcus_y);
    let max_mcu_rows_for_dri = (usize::from(u16::MAX) / mcus_x).max(1);
    let mcu_rows_per_strip = ((mcus_y + target_strips - 1) / target_strips)
        .clamp(1, max_mcu_rows_for_dri);
    let num_strips = (mcus_y + mcu_rows_per_strip - 1) / mcu_rows_per_strip;
    let restart_interval: u16 = if num_strips > 1 {
        u16::try_from(mcus_x * mcu_rows_per_strip)?
    } else {
        0
    };

    if restart_interval > 0 {
        write_segment(writer, MARKER_DRI, &restart_interval.to_be_bytes())?;
    }

    // SOF0 (8-bit, 3 components, 4:4:4)
    let mut sof = Vec::with_capacity(15);
    sof.push(8);
    sof.extend_from_slice(&height.to_be_bytes());
    sof.extend_from_slice(&width.to_be_bytes());
    sof.push(3);
    sof.extend_from_slice(&[1, 0x11, 0]);
    sof.extend_from_slice(&[2, 0x11, 1]);
    sof.extend_from_slice(&[3, 0x11, 1]);
    write_segment(writer, MARKER_SOF0, &sof)?;

    // DQT
    let mut seg = Vec::with_capacity(200);
    for (id, table) in q_tables.iter().enumerate() {
        seg.clear();
        seg.push(id as u8);
        for &z in &UNZIGZAG {
            seg.push(table[z as usize]);
        }
        write_segment(writer, MARKER_DQT, &seg)?;
    }

    // DHT
    for &(class_dest, bits, vals) in &[
        (0x00u8, &STD_LUMA_DC_CODE_LENGTHS[..], &STD_LUMA_DC_VALUES[..]),
        (0x10u8, &STD_LUMA_AC_CODE_LENGTHS[..], &STD_LUMA_AC_VALUES[..]),
        (0x01u8, &STD_CHROMA_DC_CODE_LENGTHS[..], &STD_CHROMA_DC_VALUES[..]),
        (0x11u8, &STD_CHROMA_AC_CODE_LENGTHS[..], &STD_CHROMA_AC_VALUES[..]),
    ] {
        seg.clear();
        seg.push(class_dest);
        seg.extend_from_slice(bits);
        seg.extend_from_slice(vals);
        write_segment(writer, MARKER_DHT, &seg)?;
    }

    // SOS
    write_segment(writer, MARKER_SOS, &[3, 1, 0x00, 2, 0x11, 3, 0x11, 0, 63, 0])?;

    // Encode MCU strip groups in parallel.
    let pixels = &img.data;
    let strip_bytes: Vec<Vec<u8>> = (0..num_strips)
        .into_par_iter()
        .map(|strip_idx| {
            let by0 = strip_idx * mcu_rows_per_strip;
            let by1 = (by0 + mcu_rows_per_strip).min(mcus_y);
            let strip_h_mcus = by1 - by0;
            let est = (strip_h_mcus * mcus_x * 48).max(4096);
            let mut bw = ChunkBitWriter::with_capacity(est);

            let mut y_dc = 0i32;
            let mut cb_dc = 0i32;
            let mut cr_dc = 0i32;
            let mut y_blk = [0u8; 64];
            let mut cb_blk = [0u8; 64];
            let mut cr_blk = [0u8; 64];
            let mut dct_y = [0i32; 64];
            let mut dct_cb = [0i32; 64];
            let mut dct_cr = [0i32; 64];

            let interior_bx = w / 8;
            let inv_y = &inv_q[0];
            let inv_c = &inv_q[1];

            for by in by0..by1 {
                let y0 = by * 8;
                let full_y = y0 + 8 <= h;
                let mut rows: [&[spektrafilm_math::precision::Scalar]; 8] = [&[]; 8];
                for dy in 0..8 {
                    let sy = (y0 + dy).min(h - 1);
                    let r_start = sy * w * 3;
                    rows[dy] = &pixels[r_start..r_start + w * 3];
                }

                // Fast interior blocks: no horizontal or vertical bounds checks.
                if full_y {
                    for bx in 0..interior_bx {
                        let x_off = bx * 8 * 3;
                        for dy in 0..8 {
                            let row = &rows[dy][x_off..x_off + 24];
                            let dst = dy * 8;
                            for dx in 0..8 {
                                let p = dx * 3;
                                let (yc, cb, cr) = rgb_to_ycbcr(
                                    quant_channel(row[p]),
                                    quant_channel(row[p + 1]),
                                    quant_channel(row[p + 2]),
                                );
                                y_blk[dst + dx] = yc;
                                cb_blk[dst + dx] = cb;
                                cr_blk[dst + dx] = cr;
                            }
                        }
                        encode_mcu_block(
                            &y_blk, &cb_blk, &cr_blk,
                            &mut dct_y, &mut dct_cb, &mut dct_cr,
                            inv_y, inv_c,
                            &mut y_dc, &mut cb_dc, &mut cr_dc,
                            &mut bw,
                        );
                    }
                }

                let start_edge = if full_y { interior_bx } else { 0 };
                for bx in start_edge..mcus_x {
                    let x0 = bx * 8;
                    for dy in 0..8 {
                        let row = rows[dy];
                        let dst = dy * 8;
                        for dx in 0..8 {
                            let sx = (x0 + dx).min(w - 1) * 3;
                            let (yc, cb, cr) = rgb_to_ycbcr(
                                quant_channel(row[sx]),
                                quant_channel(row[sx + 1]),
                                quant_channel(row[sx + 2]),
                            );
                            y_blk[dst + dx] = yc;
                            cb_blk[dst + dx] = cb;
                            cr_blk[dst + dx] = cr;
                        }
                    }
                    encode_mcu_block(
                        &y_blk, &cb_blk, &cr_blk,
                        &mut dct_y, &mut dct_cb, &mut dct_cr,
                        inv_y, inv_c,
                        &mut y_dc, &mut cb_dc, &mut cr_dc,
                        &mut bw,
                    );
                }
            }

            let rst = (strip_idx + 1 < num_strips).then_some((strip_idx % 8) as u8);
            bw.finish_with_restart(rst);
            bw.buf
        })
        .collect();

    for chunk in &strip_bytes {
        writer.write_all(chunk)?;
    }
    writer.write_all(&[0xFF, MARKER_EOI])?;
    Ok(())
}

#[inline(always)]
#[allow(clippy::too_many_arguments)]
fn encode_mcu_block(
    y_blk: &[u8; 64],
    cb_blk: &[u8; 64],
    cr_blk: &[u8; 64],
    dct_y: &mut [i32; 64],
    dct_cb: &mut [i32; 64],
    dct_cr: &mut [i32; 64],
    inv_y: &[f32; 64],
    inv_c: &[f32; 64],
    y_dc: &mut i32,
    cb_dc: &mut i32,
    cr_dc: &mut i32,
    bw: &mut ChunkBitWriter,
) {
    fdct(y_blk, dct_y);
    fdct(cb_blk, dct_cb);
    fdct(cr_blk, dct_cr);

    for i in 0..64 {
        dct_y[i] = ((dct_y[i] / 8) as f32 * inv_y[i]).round() as i32;
        dct_cb[i] = ((dct_cb[i] / 8) as f32 * inv_c[i]).round() as i32;
        dct_cr[i] = ((dct_cr[i] / 8) as f32 * inv_c[i]).round() as i32;
    }

    *y_dc = bw.write_block(dct_y, *y_dc, &LUMA_DC_LUT, &LUMA_AC_LUT);
    *cb_dc = bw.write_block(dct_cb, *cb_dc, &CHROMA_DC_LUT, &CHROMA_AC_LUT);
    *cr_dc = bw.write_block(dct_cr, *cr_dc, &CHROMA_DC_LUT, &CHROMA_AC_LUT);
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::ImageEncoder;
    use spektrafilm_math::precision::from_f32;

    fn sample_image(w: u32, h: u32) -> ImageBuf {
        let mut data = Vec::with_capacity((w * h * 3) as usize);
        for y in 0..h {
            for x in 0..w {
                let r = ((x as f32 * 0.67 + y as f32 * 0.21).sin() * 0.5 + 0.5).clamp(0.0, 1.0);
                let g = ((x as f32 * 0.13 + y as f32 * 0.43).cos() * 0.5 + 0.5).clamp(0.0, 1.0);
                let b = ((x as f32 / w as f32) * 0.8 + (y as f32 / h as f32) * 0.2).clamp(0.0, 1.0);
                data.push(from_f32(r));
                data.push(from_f32(g));
                data.push(from_f32(b));
            }
        }
        ImageBuf::from_data(w, h, data)
    }

    #[test]
    fn matches_reference_jpeg_encoder_across_sizes_and_odd_bounds() {
        for quality in [95u8, 100u8] {
            for (w, h) in [(1, 1), (3, 2), (7, 9), (16, 16), (127, 259), (400, 300)] {
                let img = sample_image(w, h);
                let mut fast_bytes = Vec::new();
                encode_image_jpeg(&img, &mut fast_bytes, quality, vec![], vec![]).unwrap();

                let q_u8: Vec<u8> = img.data.iter().map(|&v| quant_channel(v)).collect();
                let mut ref_bytes = Vec::new();
                let ref_enc = image::codecs::jpeg::JpegEncoder::new_with_quality(&mut ref_bytes, quality);
                ref_enc.write_image(&q_u8, w, h, image::ExtendedColorType::Rgb8).unwrap();

                let fast_dec = image::load_from_memory(&fast_bytes).unwrap().to_rgb8();
                let ref_dec = image::load_from_memory(&ref_bytes).unwrap().to_rgb8();
                assert_eq!(fast_dec.dimensions(), (w, h));
                assert_eq!(fast_dec.dimensions(), ref_dec.dimensions());

                let fast_raw = fast_dec.as_raw();
                let ref_raw = ref_dec.as_raw();
                let mut max_diff = 0i16;
                let mut sum_diff = 0u64;
                let mut fast_err = 0u64;
                let mut ref_err = 0u64;
                for ((&a, &b), &src) in fast_raw.iter().zip(ref_raw).zip(&q_u8) {
                    let diff = (i16::from(a) - i16::from(b)).abs();
                    if diff > max_diff {
                        max_diff = diff;
                    }
                    sum_diff += u64::from(diff.unsigned_abs());
                    fast_err += u64::from((i16::from(a) - i16::from(src)).unsigned_abs());
                    ref_err += u64::from((i16::from(b) - i16::from(src)).unsigned_abs());
                }
                let n = fast_raw.len() as f64;
                let mean_diff = sum_diff as f64 / n;
                let fast_mean_err = fast_err as f64 / n;
                let ref_mean_err = ref_err as f64 / n;

                // image-0.25.10's codecs/jpeg/transform.rs:172 still uses `1 << (CONST_BITS - PASS1_BITS - 1)`
                // on Pass 2 odd vertical frequencies; unbiased rounding in fdct (#48) can flip an isolated
                // high-frequency coefficient across a 0.5*Q boundary (Q = 10 chroma at q=95), shifting a few
                // pixels by several LSBs while keeping overall distortion at least as good as the reference.
                let max_allowed = if quality == 100 { 3 } else { 12 };
                assert!(
                    max_diff <= max_allowed,
                    "q={quality} size {w}x{h} max decoded delta {max_diff} > {max_allowed}"
                );
                assert!(
                    mean_diff <= 0.75,
                    "q={quality} size {w}x{h} mean decoded delta {mean_diff:.4} > 0.75"
                );
                assert!(
                    fast_mean_err <= ref_mean_err + 0.10,
                    "q={quality} size {w}x{h} fast MAE {fast_mean_err:.4} worse than ref MAE {ref_mean_err:.4}"
                );
            }
        }
    }

    #[test]
    fn fdct_pass2_odd_vertical_frequencies_have_unbiased_rounding() {
        fn ref_dct_8x(samples: &[u8; 64], u: usize, v: usize) -> f64 {
            let cu = if u == 0 { std::f64::consts::FRAC_1_SQRT_2 } else { 1.0 };
            let cv = if v == 0 { std::f64::consts::FRAC_1_SQRT_2 } else { 1.0 };
            let mut sum = 0.0;
            for y in 0..8 {
                let cy = (((2 * y + 1) * v) as f64 * std::f64::consts::PI / 16.0).cos();
                for x in 0..8 {
                    let cx = (((2 * x + 1) * u) as f64 * std::f64::consts::PI / 16.0).cos();
                    sum += (f64::from(samples[y * 8 + x]) - 128.0) * cx * cy;
                }
            }
            2.0 * cu * cv * sum
        }

        // Check odd vertical frequencies across positive and negative gradients around 128:
        // with the wrong rounding shift (1 << 10 vs 1 << 14), >> 15 floors toward -inf and biases negative.
        let mut block_a = [128u8; 64];
        let mut block_b = [128u8; 64];
        for y in 0..8 {
            for x in 0..8 {
                let delta = ((y as i32) * 3 - 10) + ((x as i32) - 3);
                block_a[y * 8 + x] = (128 + delta) as u8;
                block_b[y * 8 + x] = (128 - delta) as u8;
            }
        }

        let mut coeffs_a = [0i32; 64];
        let mut coeffs_b = [0i32; 64];
        fdct(&block_a, &mut coeffs_a);
        fdct(&block_b, &mut coeffs_b);

        for v in [1usize, 3, 5, 7] {
            for u in 0..8 {
                let got_a = coeffs_a[v * 8 + u];
                let ref_a = ref_dct_8x(&block_a, u, v);
                assert!(
                    (f64::from(got_a) - ref_a).abs() <= 0.65,
                    "a({u},{v}): got {got_a}, ref {ref_a}"
                );
                let got_b = coeffs_b[v * 8 + u];
                let ref_b = ref_dct_8x(&block_b, u, v);
                assert!(
                    (f64::from(got_b) - ref_b).abs() <= 0.65,
                    "b({u},{v}): got {got_b}, ref {ref_b}"
                );
                // Exact odd symmetry around 128: a + b should cancel within 1 LSB.
                assert!((got_a + got_b).abs() <= 1, "bias at ({u},{v}): {got_a} + {got_b}");
            }
        }
    }
}
