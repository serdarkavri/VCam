//! Bayer RAW frames as the camera delivers them, and the normalised planes the engine works on.

/// Colour filter arrangement, in the order of Android's `SENSOR_INFO_COLOR_FILTER_ARRANGEMENT`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cfa {
    Rggb,
    Grbg,
    Gbrg,
    Bggr,
}

/// Red, green or blue, as an index into an RGB triple.
pub const RED: usize = 0;
pub const GREEN: usize = 1;
pub const BLUE: usize = 2;

impl Cfa {
    pub fn from_android(value: i32) -> Option<Cfa> {
        match value {
            0 => Some(Cfa::Rggb),
            1 => Some(Cfa::Grbg),
            2 => Some(Cfa::Gbrg),
            3 => Some(Cfa::Bggr),
            _ => None,
        }
    }

    /// The colours of the 2x2 quad, row by row.
    pub fn quad(self) -> [usize; 4] {
        match self {
            Cfa::Rggb => [RED, GREEN, GREEN, BLUE],
            Cfa::Grbg => [GREEN, RED, BLUE, GREEN],
            Cfa::Gbrg => [GREEN, BLUE, RED, GREEN],
            Cfa::Bggr => [BLUE, GREEN, GREEN, RED],
        }
    }

    /// The colour of the pixel at (x, y).
    #[inline]
    pub fn color_at(self, x: usize, y: usize) -> usize {
        self.quad()[quad_index(x, y)]
    }
}

/// Position of (x, y) in its 2x2 quad, row by row.
#[inline]
pub fn quad_index(x: usize, y: usize) -> usize {
    (y & 1) * 2 + (x & 1)
}

/// A RAW_SENSOR frame: 16-bit samples, tightly packed rows.
pub struct RawFrame<'a> {
    pub data: &'a [u16],
    pub width: usize,
    pub height: usize,
    pub cfa: Cfa,
    /// Black level of each quad position, row by row.
    pub black: [f32; 4],
    pub white: f32,
}

/// A Bayer plane scaled so black is 0 and the white level 1.
#[derive(Clone)]
pub struct Plane {
    pub data: Vec<f32>,
    pub width: usize,
    pub height: usize,
    pub cfa: Cfa,
}

impl Plane {
    pub fn new(width: usize, height: usize, cfa: Cfa) -> Plane {
        Plane { data: vec![0.0; width * height], width, height, cfa }
    }

    #[inline]
    pub fn at(&self, x: usize, y: usize) -> f32 {
        self.data[y * self.width + x]
    }
}

impl RawFrame<'_> {
    pub fn normalized(&self) -> Plane {
        let mut plane = Plane::new(self.width, self.height, self.cfa);
        let mut scale = [0f32; 4];
        for (i, s) in scale.iter_mut().enumerate() {
            *s = 1.0 / (self.white - self.black[i]).max(1.0);
        }
        for y in 0..self.height {
            let row = &self.data[y * self.width..(y + 1) * self.width];
            let out = &mut plane.data[y * self.width..(y + 1) * self.width];
            for x in 0..self.width {
                let i = quad_index(x, y);
                out[x] = (row[x] as f32 - self.black[i]) * scale[i];
            }
        }
        plane
    }
}
