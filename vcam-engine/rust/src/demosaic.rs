//! Bayer to RGB.

use crate::parallel::{bands, threads};
use crate::raw::Plane;

/// Interleaved RGB, three floats a pixel.
pub struct Rgb {
    pub data: Vec<f32>,
    pub width: usize,
    pub height: usize,
}

/// Bilinear demosaic: each missing colour is the mean of its nearest samples of that colour.
pub fn bilinear(plane: &Plane) -> Rgb {
    let width = plane.width;
    let height = plane.height;
    let mut data = vec![0f32; width * height * 3];
    let at = |x: i32, y: i32| -> f32 {
        // Mirrored at the edges, which keeps the colour of the sample
        let x = if x < 0 { -x } else if x >= width as i32 { 2 * width as i32 - 2 - x } else { x };
        let y = if y < 0 { -y } else if y >= height as i32 { 2 * height as i32 - 2 - y } else { y };
        plane.data[y as usize * width + x as usize]
    };
    bands(&mut data, width * 3, threads(), |first_row, rows| {
        for (i, row) in rows.chunks_mut(width * 3).enumerate() {
            let y = (first_row + i) as i32;
            for x in 0..width as i32 {
                let color = plane.cfa.color_at(x as usize, y as usize);
                let here = at(x, y);
                let cross = (at(x - 1, y) + at(x + 1, y) + at(x, y - 1) + at(x, y + 1)) * 0.25;
                let diagonal =
                    (at(x - 1, y - 1) + at(x + 1, y - 1) + at(x - 1, y + 1) + at(x + 1, y + 1)) * 0.25;
                let horizontal = (at(x - 1, y) + at(x + 1, y)) * 0.5;
                let vertical = (at(x, y - 1) + at(x, y + 1)) * 0.5;
                let out = &mut row[x as usize * 3..x as usize * 3 + 3];
                match color {
                    1 => {
                        // Green: red and blue lie left-right on one row, up-down on the other
                        let row_color = plane.cfa.color_at((x + 1) as usize, y as usize);
                        out[1] = here;
                        out[row_color] = horizontal;
                        out[2 - row_color] = vertical;
                    }
                    c => {
                        out[c] = here;
                        out[1] = cross;
                        out[2 - c] = diagonal;
                    }
                }
            }
        }
    });
    Rgb { data, width, height }
}
