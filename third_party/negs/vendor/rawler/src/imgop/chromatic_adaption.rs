// SPDX-License-Identifier: LGPL-2.1
// Copyright 2025 Daniel Vogelbacher <daniel@chaospixel.com>

use crate::imgop::{
  matrix::{multiply, multiply_row1},
  xyz::*,
};

#[allow(clippy::excessive_precision)]
pub const BRADFORD_ADAPTION: [[f32; 3]; 3] = [
  [0.8951000, 0.2664000, -0.1614000],
  [-0.7502000, 1.7135000, 0.0367000],
  [0.0389000, -0.0685000, 1.0296000],
];

#[allow(clippy::excessive_precision)]
pub const BRADFORD_ADAPTION_INVERSE: [[f32; 3]; 3] = [
  [0.9869929, -0.1470543, 0.1599627],
  [0.4323053, 0.5183603, 0.0492912],
  [-0.0085287, 0.0400428, 0.9684867],
];

fn whitepoint_to_lms(whitepoint: &[f32; 3], adaption: &[[f32; 3]; 3]) -> [f32; 3] {
  multiply_row1(adaption, whitepoint)
}

pub fn illuminant_cct_kelvin(illuminant: &Illuminant) -> Option<f32> {
  match illuminant {
    Illuminant::A | Illuminant::Tungsten => Some(2856.0),
    Illuminant::IsoStudioTungsten => Some(3200.0),
    Illuminant::WhiteFluorescent => Some(3450.0),
    Illuminant::Fluorescent | Illuminant::CoolWhiteFluorescent => Some(4200.0),
    Illuminant::B => Some(4874.0),
    Illuminant::D50 | Illuminant::DaylightWhiteFluorescent => Some(5003.0),
    Illuminant::D55 | Illuminant::FineWeather | Illuminant::Flash => Some(5503.0),
    Illuminant::DaylightFluorescent => Some(6430.0),
    Illuminant::D65 | Illuminant::Daylight | Illuminant::CloudyWeather => Some(6504.0),
    Illuminant::C => Some(6774.0),
    Illuminant::D75 | Illuminant::Shade => Some(7504.0),
    Illuminant::Unknown => None,
  }
}

pub fn cct_to_xyz(cct_k: f32) -> [f32; 3] {
  let t = cct_k.clamp(1667.0, 25000.0) as f64;
  let (x, y) = if t < 4000.0 {
    let xc = -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910;
    let yc = if t < 2222.0 {
      -1.1063814 * xc * xc * xc - 1.34811020 * xc * xc + 2.18555832 * xc - 0.20219683
    } else {
      -0.9549476 * xc * xc * xc - 1.37418593 * xc * xc + 2.09137015 * xc - 0.16748867
    };
    (xc, yc)
  } else {
    let xd = if t <= 7000.0 {
      -4.6070e9 / (t * t * t) + 2.9678e6 / (t * t) + 0.09911e3 / t + 0.244063
    } else {
      -2.0064e9 / (t * t * t) + 1.9018e6 / (t * t) + 0.24748e3 / t + 0.237040
    };
    let yd = -3.000 * xd * xd + 2.870 * xd - 0.275;
    (xd, yd)
  };
  let y_safe = y.max(1e-6);
  let y_scale = CIE_1931_TRISTIMULUS_D65[1] as f64;
  [
    (y_scale * x / y_safe) as f32,
    y_scale as f32,
    (y_scale * (1.0 - x - y_safe) / y_safe) as f32,
  ]
}

pub fn xyz_to_mccamy_cct(xyz: [f32; 3]) -> f32 {
  let sum = xyz[0] + xyz[1] + xyz[2];
  if !sum.is_finite() || sum <= 1e-6 {
    return 6504.0;
  }
  let x = xyz[0] / sum;
  let y = xyz[1] / sum;
  let denom = 0.1858 - y;
  if !denom.is_finite() || denom.abs() < 1e-5 {
    return 6504.0;
  }
  let n = (x - 0.3320) / denom;
  let cct = 449.0 * n * n * n + 3525.0 * n * n + 6823.3 * n + 5520.33;
  if cct.is_finite() { cct.clamp(1667.0, 25000.0) } else { 6504.0 }
}

pub fn bradford_adapt_xyz(src_xyz: [f32; 3], dst_xyz: [f32; 3]) -> [[f32; 3]; 3] {
  let norm = |v: [f32; 3]| -> [f32; 3] {
    let y = v[1].abs().max(1e-6);
    [v[0] / y, v[1] / y, v[2] / y]
  };
  let lms_src = whitepoint_to_lms(&norm(src_xyz), &BRADFORD_ADAPTION);
  let lms_dst = whitepoint_to_lms(&norm(dst_xyz), &BRADFORD_ADAPTION);

  let diag = [
    [lms_dst[0] / lms_src[0], 0.0, 0.0], //
    [0.0, lms_dst[1] / lms_src[1], 0.0], //
    [0.0, 0.0, lms_dst[2] / lms_src[2]], //
  ];

  multiply(&multiply(&BRADFORD_ADAPTION_INVERSE, &diag), &BRADFORD_ADAPTION)
}

#[allow(non_snake_case)]
pub fn illuminant_to_XYZ_tristimulus(illuminant: &Illuminant) -> [f32; 3] {
  match illuminant {
    Illuminant::Unknown | Illuminant::Daylight | Illuminant::CloudyWeather | Illuminant::D65 => CIE_1931_TRISTIMULUS_D65,
    Illuminant::Fluorescent | Illuminant::CoolWhiteFluorescent => cct_to_xyz(4200.0),
    Illuminant::Tungsten | Illuminant::A => CIE_1931_TRISTIMULUS_A,
    Illuminant::IsoStudioTungsten => cct_to_xyz(3200.0),
    Illuminant::Flash | Illuminant::FineWeather | Illuminant::D55 => CIE_1931_TRISTIMULUS_D55,
    Illuminant::Shade | Illuminant::D75 => CIE_1931_TRISTIMULUS_D75,
    Illuminant::DaylightFluorescent => cct_to_xyz(6430.0),
    Illuminant::DaylightWhiteFluorescent | Illuminant::D50 => CIE_1931_TRISTIMULUS_D50,
    Illuminant::WhiteFluorescent => cct_to_xyz(3450.0),
    Illuminant::B => CIE_1931_TRISTIMULUS_B,
    Illuminant::C => CIE_1931_TRISTIMULUS_C,
  }
}

// See http://www.brucelindbloom.com/index.html?Eqn_RGB_XYZ_Matrix.html
pub fn bradford_adaption_matrix(src_illu: &Illuminant, dst_illu: &Illuminant) -> [[f32; 3]; 3] {
  let tristimulus_src = illuminant_to_XYZ_tristimulus(src_illu);
  let tristimulus_dst = illuminant_to_XYZ_tristimulus(dst_illu);
  bradford_adapt_xyz(tristimulus_src, tristimulus_dst)
}

pub fn adapt_bradford(src_illu: &Illuminant, dst_illu: &Illuminant, src_matrix: &[[f32; 3]; 3]) -> [[f32; 3]; 3] {
  let adaption = bradford_adaption_matrix(src_illu, dst_illu);
  multiply(src_matrix, &adaption)
}

#[cfg(test)]
mod tests {
  use approx::assert_relative_eq;

  use crate::imgop::matrix::transform_2d;

  use super::*;

  #[test]
  fn adaption_test() -> std::result::Result<(), Box<dyn std::error::Error>> {
    let m = bradford_adaption_matrix(&Illuminant::A, &Illuminant::B);
    eprintln!("Matrix: {:?}", m);
    let expected = [
      [0.89051634_f32, -0.08291367, 0.2680946],
      [-0.09715235, 1.0754263, 0.08794621],
      [0.053896993, -0.0908558, 2.4838552],
    ];

    assert_relative_eq!(transform_2d(&m).as_slice(), transform_2d(&expected).as_slice(), epsilon = f32::EPSILON);

    Ok(())
  }
}
