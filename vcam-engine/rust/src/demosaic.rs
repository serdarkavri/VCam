//! Bayer to RGB.

use crate::parallel::{bands, threads};
use crate::raw::{Plane, BLUE, GREEN, RED};

/// Interleaved RGB, three floats a pixel.
pub struct Rgb {
    pub data: Vec<f32>,
    pub width: usize,
    pub height: usize,
}

/// Malvar-He-Cutler: bilinear interpolation corrected by the gradient of the colour that was
/// sampled, from 5x5 neighbourhoods. Edges stay sharp and free of the zipper pattern bilinear
/// leaves, at a fraction of the cost of the adaptive methods.
pub fn malvar(plane: &Plane) -> Rgb {
    let width = plane.width;
    let height = plane.height;
    let mut data = vec![0f32; width * height * 3];
    let w = width as i32;
    let h = height as i32;
    // Mirrored at the edges, which keeps the colour of the sample
    let at = |x: i32, y: i32| -> f32 {
        let x = if x < 0 { -x } else if x >= w { 2 * w - 2 - x } else { x };
        let y = if y < 0 { -y } else if y >= h { 2 * h - 2 - y } else { y };
        plane.data[y as usize * width + x as usize]
    };
    bands(&mut data, width * 3, threads(), |first_row, rows| {
        for (i, row) in rows.chunks_mut(width * 3).enumerate() {
            let y = (first_row + i) as i32;
            for x in 0..w {
                let c = at(x, y);
                let n1 = at(x, y - 1);
                let s1 = at(x, y + 1);
                let w1 = at(x - 1, y);
                let e1 = at(x + 1, y);
                let n2 = at(x, y - 2);
                let s2 = at(x, y + 2);
                let w2 = at(x - 2, y);
                let e2 = at(x + 2, y);
                let diagonal = at(x - 1, y - 1) + at(x + 1, y - 1) + at(x - 1, y + 1) + at(x + 1, y + 1);
                let cross = n1 + s1 + w1 + e1;
                let far = n2 + s2 + w2 + e2;

                let out = &mut row[x as usize * 3..x as usize * 3 + 3];
                let color = plane.cfa.color_at(x as usize, y as usize);
                if color == GREEN {
                    // The colour to the left and right, and the one above and below
                    let horizontal = plane.cfa.color_at((x + 1) as usize, y as usize);
                    let vertical = RED + BLUE - horizontal;
                    let along_row = (5.0 * c + 4.0 * (w1 + e1) - diagonal - (w2 + e2)
                        + 0.5 * (n2 + s2))
                        / 8.0;
                    let along_column = (5.0 * c + 4.0 * (n1 + s1) - diagonal - (n2 + s2)
                        + 0.5 * (w2 + e2))
                        / 8.0;
                    out[GREEN] = c;
                    out[horizontal] = along_row.max(0.0);
                    out[vertical] = along_column.max(0.0);
                } else {
                    let green = (4.0 * c + 2.0 * cross - far) / 8.0;
                    let opposite = (6.0 * c + 2.0 * diagonal - 1.5 * far) / 8.0;
                    out[color] = c;
                    out[GREEN] = green.max(0.0);
                    out[RED + BLUE - color] = opposite.max(0.0);
                }
            }
        }
    });
    Rgb { data, width, height }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::raw::Cfa;

    #[test]
    fn flat_colour_stays_flat() {
        for cfa in [Cfa::Rggb, Cfa::Grbg, Cfa::Gbrg, Cfa::Bggr] {
            let mut plane = Plane::new(16, 12, cfa);
            let colour = [0.3, 0.5, 0.2];
            for y in 0..12 {
                for x in 0..16 {
                    plane.data[y * 16 + x] = colour[cfa.color_at(x, y)];
                }
            }
            let rgb = malvar(&plane);
            for px in rgb.data.chunks(3) {
                for c in 0..3 {
                    assert!((px[c] - colour[c]).abs() < 1e-5, "{cfa:?} {px:?}");
                }
            }
        }
    }
}
