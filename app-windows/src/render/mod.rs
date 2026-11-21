//! The desktop half of rendering: fonts loaded from the Windows font folder, the widgets built
//! on them, the colour scheme and the pixel order a layered window wants.
//!
//! The creature itself and the drawing helpers live in `pip-draw`, which has no operating system
//! in it and is shared with the phone (§50). They are re-exported here so every call site in this
//! shell still says `crate::render::…`.

pub use pip_draw::*;

pub mod text;
pub mod ui;

use pip_core::settings::{PetColor, Theme as ThemePref};

/// Windows composites a layered window from BGRA; tiny-skia hands back RGBA.
pub fn rgba_to_bgra(data: &mut [u8]) {
    for px in data.chunks_exact_mut(4) {
        px.swap(0, 2);
    }
}

/// Resolved colours for one render.
#[derive(Clone, Copy, Debug)]
pub struct Palette {
    pub dark: bool,
    pub window: u32,
    pub surface: u32,
    pub surface2: u32,
    pub text: u32,
    pub muted: u32,
    /// The dark line drawn round every panel, button, plate and chip (§75).
    ///
    /// The storybook kits Andre keeps pointing at are not defined by their texture — they are
    /// defined by the fact that *everything has an outline*. Take the outlines off and the same
    /// colours read as a flat modern app; put them on and plain rounded rectangles read as
    /// carved pieces. It is the cheapest characterful thing a procedural renderer can do.
    pub outline: u32,
    pub border: u32,
    pub accent: u32,
    /// The colour of a thing you press. Amber in both themes, because in these kits "button" is
    /// a colour as much as a shape, and it has to stay itself whatever the companion is painted.
    pub warm: u32,
    pub on_accent: u32,
    pub body: u32,
}

impl Palette {
    pub fn new(pref: ThemePref, pet: PetColor) -> Palette {
        let dark = match pref {
            ThemePref::Dark => true,
            ThemePref::Light => false,
            ThemePref::System => crate::platform::system_dark_mode(),
        };
        let accent = pet.accent();
        if dark {
            // Night in the same world: the stone goes to dusk, the greens and the amber stay.
            Palette {
                dark,
                window: 0x1B2A2E,
                surface: 0x3B4140,
                surface2: 0x4A514E,
                text: 0xF4EFE2,
                muted: 0xA9A796,
                outline: 0x141C1F,
                border: 0x5A615D,
                accent: mix(accent, 0xFFFFFF, 0.18),
                warm: 0xE8872B,
                on_accent: 0xFFFFFF,
                body: pet.rgb(),
            }
        } else {
            // Daylight: teal sky, warm stone slabs, and a dark line round everything (§75).
            Palette {
                dark,
                window: 0x8FC9C4,
                surface: 0xE9E2CF,
                surface2: 0xD6CDB5,
                text: 0x4A4234,
                muted: 0x766B57,
                outline: 0x3E3A2E,
                border: 0xBFB49A,
                accent,
                warm: 0xF08A2E,
                on_accent: 0xFFFFFF,
                body: pet.rgb(),
            }
        }
    }
}
