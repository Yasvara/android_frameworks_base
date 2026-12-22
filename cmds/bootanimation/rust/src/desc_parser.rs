// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Complete `desc.txt` and `trim.txt` parser matching Android 17 `BootAnimation.cpp`
//! (`WIDTH HEIGHT FPS [PROGRESS]`, `dynamic_colors`, `device_colors`, `p`/`c`/`f` parts,
//! `#RRGGBB` backgrounds, clock coordinates, and `$SYSTEM` recursion).

pub const TEXT_CENTER_VALUE: i32 = i32::MAX;
pub const TEXT_MISSING_VALUE: i32 = i32::MIN;
pub const DYNAMIC_COLOR_COUNT: usize = 4;

#[derive(Clone, Debug, PartialEq)]
pub struct ColorPalette {
    pub sku: String,
    pub colors: [[f32; 3]; DYNAMIC_COLOR_COUNT],
}

#[derive(Clone, Debug, PartialEq)]
pub struct PartDesc {
    pub path_type: char, // 'p', 'c', 'f', or '$' for $SYSTEM
    pub count: i32,
    pub pause: i32,
    pub path: String,
    pub play_until_complete: bool,
    pub frames_to_fade_count: i32,
    pub background_color: [f32; 3],
    pub clock_pos_x: i32,
    pub clock_pos_y: i32,
    pub use_dynamic_coloring: bool,
    pub post_dynamic_coloring: bool,
    pub is_system_include: bool,
}

impl PartDesc {
    #[inline]
    pub fn has_fading_phase(&self) -> bool {
        !self.play_until_complete && self.frames_to_fade_count > 0
    }

    #[inline]
    pub fn valid_clock(&self) -> bool {
        self.clock_pos_x != TEXT_MISSING_VALUE && self.clock_pos_y != TEXT_MISSING_VALUE
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct AnimationDesc {
    pub width: i32,
    pub height: i32,
    pub fps: i32,
    pub progress_enabled: bool,
    pub dynamic_coloring_enabled: bool,
    pub color_transition_start: i32,
    pub color_transition_end: i32,
    pub start_colors: [[f32; 3]; DYNAMIC_COLOR_COUNT],
    pub color_palettes: Vec<ColorPalette>,
    pub has_device_colors: bool,
    pub parts: Vec<PartDesc>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct TrimRect {
    pub width: i32,
    pub height: i32,
    pub x: i32,
    pub y: i32,
}

/// Parses an HTML-style `#RRGGBB` or `RRGGBB` hex string into normalized RGB floats.
pub fn parse_hex_color(s: &str) -> Option<[f32; 3]> {
    let hex = s.strip_prefix('#').unwrap_or(s);
    if hex.len() != 6 {
        return None;
    }
    let bytes = hex.as_bytes();
    let mut out = [0.0f32; 3];
    for i in 0..3 {
        let hi = hex_nibble(bytes[2 * i])?;
        let lo = hex_nibble(bytes[2 * i + 1])?;
        out[i] = ((hi << 4) | lo) as f32 / 255.0;
    }
    Some(out)
}

#[inline]
fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'A'..=b'F' => Some(b - b'A' + 10),
        b'a'..=b'f' => Some(b - b'a' + 10),
        _ => None,
    }
}

/// Parses a signed decimal Android ARGB integer string (e.g. `"-2757722"`) into RGB floats.
pub fn parse_color_decimal_string(s: &str, default_color: [f32; 3]) -> [f32; 3] {
    let trimmed = s.trim();
    if trimmed.is_empty() {
        return default_color;
    }
    let Ok(val) = trimmed.parse::<i32>() else {
        return default_color;
    };
    let r = ((val >> 16) & 0xFF) as f32 / 255.0;
    let g = ((val >> 8) & 0xFF) as f32 / 255.0;
    let b = (val & 0xFF) as f32 / 255.0;
    [r, g, b]
}

fn parse_text_coord(s: &str) -> Option<i32> {
    if s == "c" {
        return Some(TEXT_CENTER_VALUE);
    }
    let val = if let Some(hex) = s.strip_prefix("0x").or_else(|| s.strip_prefix("0X")) {
        i32::from_str_radix(hex, 16).ok()?
    } else {
        s.parse::<i32>().ok()?
    };
    if val == i32::MAX || val == i32::MIN {
        return None;
    }
    Some(val)
}

pub fn parse_position(str1: Option<&str>, str2: Option<&str>) -> (i32, i32) {
    match (str1, str2) {
        (None, _) | (Some(""), _) => (TEXT_MISSING_VALUE, TEXT_MISSING_VALUE),
        (Some(s1), None) | (Some(s1), Some("")) => {
            if let Some(y) = parse_text_coord(s1) {
                (TEXT_CENTER_VALUE, y)
            } else {
                (TEXT_MISSING_VALUE, TEXT_MISSING_VALUE)
            }
        }
        (Some(s1), Some(s2)) => {
            if let (Some(x), Some(y)) = (parse_text_coord(s1), parse_text_coord(s2)) {
                (x, y)
            } else {
                (TEXT_MISSING_VALUE, TEXT_MISSING_VALUE)
            }
        }
    }
}

/// Parses a `desc.txt` file into an `AnimationDesc`.
pub fn parse_desc(content: &str, unified_bootanim_enabled: bool) -> AnimationDesc {
    let mut anim = AnimationDesc::default();
    let mut dynamic_part_name = String::new();
    let mut post_dynamic_coloring = false;

    for raw_line in content.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if line == "$SYSTEM" {
            anim.parts.push(PartDesc {
                path_type: '$',
                count: 1,
                pause: 0,
                path: String::new(),
                play_until_complete: false,
                frames_to_fade_count: 0,
                background_color: [0.0, 0.0, 0.0],
                clock_pos_x: TEXT_MISSING_VALUE,
                clock_pos_y: TEXT_MISSING_VALUE,
                use_dynamic_coloring: false,
                post_dynamic_coloring: false,
                is_system_include: true,
            });
            continue;
        }

        let tokens: Vec<&str> = line.split_whitespace().collect();
        if tokens.is_empty() {
            continue;
        }

        // 1. Header line: WIDTH HEIGHT FPS [PROGRESS]
        if (tokens.len() == 3 || tokens.len() == 4)
            && tokens[0].parse::<i32>().is_ok()
            && tokens[1].parse::<i32>().is_ok()
            && tokens[2].parse::<i32>().is_ok()
        {
            anim.width = tokens[0].parse().unwrap_or(0);
            anim.height = tokens[1].parse().unwrap_or(0);
            anim.fps = tokens[2].parse().unwrap_or(0);
            anim.progress_enabled = tokens
                .get(3)
                .and_then(|s| s.parse::<i32>().ok())
                .map(|v| v != 0)
                .unwrap_or(false);
            continue;
        }

        // 2. dynamic_colors PATH #C0 #C1 #C2 #C3 [START END]
        if tokens[0] == "dynamic_colors" && tokens.len() >= 6 {
            anim.dynamic_coloring_enabled = true;
            dynamic_part_name = tokens[1].to_string();
            for i in 0..DYNAMIC_COLOR_COUNT {
                if let Some(c) = parse_hex_color(tokens[2 + i]) {
                    anim.start_colors[i] = c;
                }
            }
            if tokens.len() >= 8 {
                anim.color_transition_start = tokens[6].parse().unwrap_or(0);
                anim.color_transition_end = tokens[7].parse().unwrap_or(0);
            }
            continue;
        }

        // 3. device_colors SKU #C0 #C1 #C2 #C3
        if unified_bootanim_enabled && tokens[0] == "device_colors" && tokens.len() >= 6 {
            if let (Some(c0), Some(c1), Some(c2), Some(c3)) = (
                parse_hex_color(tokens[2]),
                parse_hex_color(tokens[3]),
                parse_hex_color(tokens[4]),
                parse_hex_color(tokens[5]),
            ) {
                anim.color_palettes.push(ColorPalette {
                    sku: tokens[1].to_string(),
                    colors: [c0, c1, c2, c3],
                });
                anim.has_device_colors = true;
            }
            continue;
        }

        // 4. Part line: TYPE COUNT PAUSE PATH [FADE] [#RGBHEX [CLOCK1 [CLOCK2]]]
        if tokens.len() >= 4 && tokens[0].len() == 1 {
            let path_type = tokens[0].as_bytes()[0] as char;
            if let (Ok(count), Ok(pause)) = (tokens[1].parse::<i32>(), tokens[2].parse::<i32>()) {
                let path = tokens[3].to_string();
                let mut idx = 4usize;
                let mut frames_to_fade_count = 0i32;
                if path_type == 'f' {
                    if let Some(fade_tok) = tokens.get(idx) {
                        if let Ok(fade) = fade_tok.parse::<i32>() {
                            frames_to_fade_count = fade;
                            idx += 1;
                        }
                    }
                }

                let mut background_color = [0.0f32; 3];
                if let Some(color_tok) = tokens.get(idx) {
                    if color_tok.starts_with('#') {
                        if let Some(rgb) = parse_hex_color(color_tok) {
                            background_color = rgb;
                        }
                        idx += 1;
                    }
                }

                let clock1 = tokens.get(idx).copied();
                let clock2 = tokens.get(idx + 1).copied();
                let (clock_pos_x, clock_pos_y) = parse_position(clock1, clock2);

                let (use_dyn, post_dyn) = if !dynamic_part_name.is_empty() && path == dynamic_part_name
                {
                    post_dynamic_coloring = true;
                    (true, false)
                } else {
                    (false, post_dynamic_coloring)
                };

                anim.parts.push(PartDesc {
                    path_type,
                    count,
                    pause,
                    path,
                    play_until_complete: path_type == 'c',
                    frames_to_fade_count,
                    background_color,
                    clock_pos_x,
                    clock_pos_y,
                    use_dynamic_coloring: use_dyn,
                    post_dynamic_coloring: post_dyn,
                    is_system_include: false,
                });
            }
        }
    }

    anim
}

/// Parses `trim.txt` lines of the form `WxH+X+Y`.
pub fn parse_trim_txt(content: &str) -> Vec<TrimRect> {
    let mut out = Vec::new();
    for raw_line in content.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        let Some((wh, rest)) = line.split_once('+') else {
            break;
        };
        let Some((w_str, h_str)) = wh.split_once('x') else {
            break;
        };
        let Some((x_str, y_str)) = rest.split_once('+') else {
            break;
        };
        if let (Ok(width), Ok(height), Ok(x), Ok(y)) = (
            w_str.parse::<i32>(),
            h_str.parse::<i32>(),
            x_str.parse::<i32>(),
            y_str.parse::<i32>(),
        ) {
            out.push(TrimRect {
                width,
                height,
                x,
                y,
            });
        } else {
            break;
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_full_desc_with_dynamic_and_device_colors() {
        let input = "\
1080 2400 60 1
dynamic_colors part1 #112233 #445566 #778899 #AABBCC 10 50
device_colors blk #010203 #040506 #070809 #0A0B0C
c 1 0 part0 #000000
p 0 10 part1 #FFFFFF c -24
f 0 0 part2 15 #102030 16 c
$SYSTEM
";
        let desc = parse_desc(input, true);
        assert_eq!(desc.width, 1080);
        assert_eq!(desc.height, 2400);
        assert_eq!(desc.fps, 60);
        assert!(desc.progress_enabled);
        assert!(desc.dynamic_coloring_enabled);
        assert_eq!(desc.color_transition_start, 10);
        assert_eq!(desc.color_transition_end, 50);
        assert!(desc.has_device_colors);
        assert_eq!(desc.color_palettes.len(), 1);
        assert_eq!(desc.color_palettes[0].sku, "blk");

        assert_eq!(desc.parts.len(), 4);
        assert!(desc.parts[0].play_until_complete);
        assert!(!desc.parts[0].use_dynamic_coloring);
        assert!(!desc.parts[0].post_dynamic_coloring);

        assert!(desc.parts[1].use_dynamic_coloring);
        assert_eq!(desc.parts[1].clock_pos_x, TEXT_CENTER_VALUE);
        assert_eq!(desc.parts[1].clock_pos_y, -24);

        assert!(desc.parts[2].has_fading_phase());
        assert_eq!(desc.parts[2].frames_to_fade_count, 15);
        assert!(desc.parts[2].post_dynamic_coloring);
        assert_eq!(desc.parts[2].clock_pos_x, 16);
        assert_eq!(desc.parts[2].clock_pos_y, TEXT_CENTER_VALUE);

        assert!(desc.parts[3].is_system_include);
    }

    #[test]
    fn parses_trim_lines() {
        let trim = "713x165+388+914\n708x152+388+912\n";
        let rects = parse_trim_txt(trim);
        assert_eq!(rects.len(), 2);
        assert_eq!(
            rects[0],
            TrimRect {
                width: 713,
                height: 165,
                x: 388,
                y: 914
            }
        );
    }
}
