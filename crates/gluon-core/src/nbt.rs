//! Depth-limited iterative NBT codec and fast selective flat section extractor.
//!
//! Adapted from `RadByte/RadCore/src/protocol/nbt.rs`.

use std::collections::BTreeMap;

use bytes::{Buf, BufMut};

use crate::error::{GluonError, Result};

/// Maximum allowed nesting depth for NBT compounds and lists.
pub const MAX_NBT_DEPTH: usize = 512;

/// Maximum cumulative allocation budget for a single NBT document (16 MiB).
pub const MAX_NBT_ALLOC_BYTES: usize = 16 * 1024 * 1024;

/// Magic header for flat extracted vanilla section buffers (`GLFS`).
pub const FLAT_SECTIONS_MAGIC: &[u8; 4] = b"GLFS";

/// A Named Binary Tag (NBT) value.
#[derive(Debug, Clone, PartialEq)]
pub enum NbtTag {
    Byte(i8),
    Short(i16),
    Int(i32),
    Long(i64),
    Float(f32),
    Double(f64),
    ByteArray(Vec<i8>),
    String(String),
    List(Vec<NbtTag>),
    Compound(BTreeMap<String, NbtTag>),
    IntArray(Vec<i32>),
    LongArray(Vec<i64>),
}

impl NbtTag {
    #[must_use]
    pub const fn tag_id(&self) -> u8 {
        match self {
            Self::Byte(_) => 1,
            Self::Short(_) => 2,
            Self::Int(_) => 3,
            Self::Long(_) => 4,
            Self::Float(_) => 5,
            Self::Double(_) => 6,
            Self::ByteArray(_) => 7,
            Self::String(_) => 8,
            Self::List(_) => 9,
            Self::Compound(_) => 10,
            Self::IntArray(_) => 11,
            Self::LongArray(_) => 12,
        }
    }
}

#[inline]
fn charge_budget(budget: &mut usize, bytes: usize) -> Result<()> {
    *budget = budget.checked_sub(bytes).ok_or_else(|| {
        GluonError::Nbt(format!(
            "NBT exceeds {MAX_NBT_ALLOC_BYTES} byte allocation budget"
        ))
    })?;
    Ok(())
}

#[inline]
fn ensure_remaining(buf: &impl Buf, needed: usize) -> Result<()> {
    if buf.remaining() < needed {
        Err(GluonError::UnexpectedEof {
            needed: needed - buf.remaining(),
        })
    } else {
        Ok(())
    }
}

fn read_nbt_string(buf: &mut impl Buf) -> Result<String> {
    ensure_remaining(buf, 2)?;
    let len = usize::from(buf.get_u16());
    ensure_remaining(buf, len)?;
    let mut raw = vec![0u8; len];
    buf.copy_to_slice(&mut raw);
    String::from_utf8(raw).map_err(|e| GluonError::Nbt(format!("invalid utf8 string: {e}")))
}

fn write_nbt_string(s: &str, buf: &mut impl BufMut) -> Result<()> {
    let len = u16::try_from(s.len())
        .map_err(|_| GluonError::Nbt("NBT string exceeds 65535 bytes".into()))?;
    buf.put_u16(len);
    buf.put_slice(s.as_bytes());
    Ok(())
}

/// Decodes a Network NBT root tag (no root name).
pub fn decode_network_nbt(buf: &mut impl Buf) -> Result<NbtTag> {
    ensure_remaining(buf, 1)?;
    let tag_id = buf.get_u8();
    if tag_id == 0 {
        return Err(GluonError::Nbt("unexpected TAG_End at root".into()));
    }
    let mut budget = MAX_NBT_ALLOC_BYTES;
    decode_payload(buf, tag_id, &mut budget)
}

/// Encodes a Network NBT root tag (no root name).
pub fn encode_network_nbt(tag: &NbtTag, buf: &mut impl BufMut) -> Result<()> {
    buf.put_u8(tag.tag_id());
    encode_payload(tag, buf, 0)
}

/// Decodes a standard named NBT root tag (as stored inside `.mca` and `level.dat`).
pub fn decode_named_nbt(buf: &mut impl Buf) -> Result<(String, NbtTag)> {
    ensure_remaining(buf, 1)?;
    let tag_id = buf.get_u8();
    if tag_id == 0 {
        return Err(GluonError::Nbt("unexpected TAG_End at root".into()));
    }
    let name = read_nbt_string(buf)?;
    let mut budget = MAX_NBT_ALLOC_BYTES;
    let tag = decode_payload(buf, tag_id, &mut budget)?;
    Ok((name, tag))
}

/// Encodes a standard named NBT root tag.
pub fn encode_named_nbt(name: &str, tag: &NbtTag, buf: &mut impl BufMut) -> Result<()> {
    buf.put_u8(tag.tag_id());
    write_nbt_string(name, buf)?;
    encode_payload(tag, buf, 0)
}

fn decode_payload(buf: &mut impl Buf, root_tag_id: u8, budget: &mut usize) -> Result<NbtTag> {
    enum Frame {
        List {
            elem_id: u8,
            remaining: usize,
            list: Vec<NbtTag>,
        },
        Compound {
            map: BTreeMap<String, NbtTag>,
            pending_key: String,
        },
    }

    let mut stack: Vec<Frame> = Vec::new();
    let mut current_tag_id = root_tag_id;

    loop {
        if stack.len() > MAX_NBT_DEPTH {
            return Err(GluonError::Nbt(format!(
                "exceeded max NBT depth {MAX_NBT_DEPTH}"
            )));
        }

        let completed: NbtTag = match current_tag_id {
            1 => {
                ensure_remaining(buf, 1)?;
                NbtTag::Byte(buf.get_i8())
            }
            2 => {
                ensure_remaining(buf, 2)?;
                NbtTag::Short(buf.get_i16())
            }
            3 => {
                ensure_remaining(buf, 4)?;
                NbtTag::Int(buf.get_i32())
            }
            4 => {
                ensure_remaining(buf, 8)?;
                NbtTag::Long(buf.get_i64())
            }
            5 => {
                ensure_remaining(buf, 4)?;
                NbtTag::Float(buf.get_f32())
            }
            6 => {
                ensure_remaining(buf, 8)?;
                NbtTag::Double(buf.get_f64())
            }
            7 => {
                ensure_remaining(buf, 4)?;
                let len = buf.get_i32();
                if len < 0 {
                    return Err(GluonError::Nbt(format!("negative byte array len: {len}")));
                }
                let len = len as usize;
                ensure_remaining(buf, len)?;
                charge_budget(budget, len)?;
                let mut out = Vec::with_capacity(len);
                for _ in 0..len {
                    out.push(buf.get_i8());
                }
                NbtTag::ByteArray(out)
            }
            8 => {
                let s = read_nbt_string(buf)?;
                charge_budget(budget, s.len())?;
                NbtTag::String(s)
            }
            9 => {
                ensure_remaining(buf, 5)?;
                let elem_id = buf.get_u8();
                let len = buf.get_i32();
                if len < 0 {
                    return Err(GluonError::Nbt(format!("negative list len: {len}")));
                }
                let len = len as usize;
                if elem_id == 0 && len > 0 {
                    return Err(GluonError::Nbt(
                        "non-empty TAG_List with TAG_End elements".into(),
                    ));
                }
                if len == 0 {
                    NbtTag::List(Vec::new())
                } else {
                    charge_budget(budget, len.saturating_mul(std::mem::size_of::<NbtTag>()))?;
                    stack.push(Frame::List {
                        elem_id,
                        remaining: len,
                        list: Vec::with_capacity(len.min(1024)),
                    });
                    current_tag_id = elem_id;
                    continue;
                }
            }
            10 => {
                ensure_remaining(buf, 1)?;
                let next_id = buf.get_u8();
                if next_id == 0 {
                    NbtTag::Compound(BTreeMap::new())
                } else {
                    let key = read_nbt_string(buf)?;
                    charge_budget(budget, key.len())?;
                    stack.push(Frame::Compound {
                        map: BTreeMap::new(),
                        pending_key: key,
                    });
                    current_tag_id = next_id;
                    continue;
                }
            }
            11 => {
                ensure_remaining(buf, 4)?;
                let len = buf.get_i32();
                if len < 0 {
                    return Err(GluonError::Nbt(format!("negative int array len: {len}")));
                }
                let len = len as usize;
                let byte_len = len
                    .checked_mul(4)
                    .ok_or_else(|| GluonError::Nbt("int array length overflow".into()))?;
                ensure_remaining(buf, byte_len)?;
                charge_budget(budget, byte_len)?;
                let mut out = Vec::with_capacity(len);
                for _ in 0..len {
                    out.push(buf.get_i32());
                }
                NbtTag::IntArray(out)
            }
            12 => {
                ensure_remaining(buf, 4)?;
                let len = buf.get_i32();
                if len < 0 {
                    return Err(GluonError::Nbt(format!("negative long array len: {len}")));
                }
                let len = len as usize;
                let byte_len = len
                    .checked_mul(8)
                    .ok_or_else(|| GluonError::Nbt("long array length overflow".into()))?;
                ensure_remaining(buf, byte_len)?;
                charge_budget(budget, byte_len)?;
                let mut out = Vec::with_capacity(len);
                for _ in 0..len {
                    out.push(buf.get_i64());
                }
                NbtTag::LongArray(out)
            }
            other => return Err(GluonError::Nbt(format!("unknown NBT tag id: {other}"))),
        };

        let mut value = completed;
        loop {
            match stack.pop() {
                None => return Ok(value),
                Some(Frame::List {
                    elem_id,
                    remaining,
                    mut list,
                }) => {
                    list.push(value);
                    let rem = remaining - 1;
                    if rem > 0 {
                        stack.push(Frame::List {
                            elem_id,
                            remaining: rem,
                            list,
                        });
                        current_tag_id = elem_id;
                        break;
                    }
                    value = NbtTag::List(list);
                }
                Some(Frame::Compound {
                    mut map,
                    pending_key,
                }) => {
                    map.insert(pending_key, value);
                    ensure_remaining(buf, 1)?;
                    let next_id = buf.get_u8();
                    if next_id == 0 {
                        value = NbtTag::Compound(map);
                    } else {
                        let key = read_nbt_string(buf)?;
                        charge_budget(budget, key.len())?;
                        stack.push(Frame::Compound {
                            map,
                            pending_key: key,
                        });
                        current_tag_id = next_id;
                        break;
                    }
                }
            }
        }
    }
}

fn encode_payload(tag: &NbtTag, buf: &mut impl BufMut, depth: usize) -> Result<()> {
    if depth > MAX_NBT_DEPTH {
        return Err(GluonError::Nbt(format!(
            "exceeded max NBT depth {MAX_NBT_DEPTH}"
        )));
    }
    match tag {
        NbtTag::Byte(v) => buf.put_i8(*v),
        NbtTag::Short(v) => buf.put_i16(*v),
        NbtTag::Int(v) => buf.put_i32(*v),
        NbtTag::Long(v) => buf.put_i64(*v),
        NbtTag::Float(v) => buf.put_f32(*v),
        NbtTag::Double(v) => buf.put_f64(*v),
        NbtTag::ByteArray(v) => {
            buf.put_i32(v.len() as i32);
            for &b in v {
                buf.put_i8(b);
            }
        }
        NbtTag::String(s) => write_nbt_string(s, buf)?,
        NbtTag::List(items) => {
            let elem_id = items.first().map_or(0, NbtTag::tag_id);
            buf.put_u8(elem_id);
            buf.put_i32(items.len() as i32);
            for item in items {
                if item.tag_id() != elem_id {
                    return Err(GluonError::Nbt("heterogeneous TAG_List".into()));
                }
                encode_payload(item, buf, depth + 1)?;
            }
        }
        NbtTag::Compound(map) => {
            for (k, v) in map {
                buf.put_u8(v.tag_id());
                write_nbt_string(k, buf)?;
                encode_payload(v, buf, depth + 1)?;
            }
            buf.put_u8(0);
        }
        NbtTag::IntArray(v) => {
            buf.put_i32(v.len() as i32);
            for &i in v {
                buf.put_i32(i);
            }
        }
        NbtTag::LongArray(v) => {
            buf.put_i32(v.len() as i32);
            for &l in v {
                buf.put_i64(l);
            }
        }
    }
    Ok(())
}

/// Cursor-based zero-allocation NBT skipper over a `&[u8]` slice.
struct SliceCursor<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> SliceCursor<'a> {
    #[inline]
    fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0 }
    }

    #[inline]
    fn read_u8(&mut self) -> Result<u8> {
        let b = *self
            .data
            .get(self.pos)
            .ok_or(GluonError::UnexpectedEof { needed: 1 })?;
        self.pos += 1;
        Ok(b)
    }

    #[inline]
    fn read_i8(&mut self) -> Result<i8> {
        Ok(self.read_u8()? as i8)
    }

    #[inline]
    fn read_u16(&mut self) -> Result<u16> {
        let end = self
            .pos
            .checked_add(2)
            .ok_or(GluonError::UnexpectedEof { needed: 2 })?;
        let s = self
            .data
            .get(self.pos..end)
            .ok_or_else(|| GluonError::UnexpectedEof {
                needed: end.saturating_sub(self.data.len()),
            })?;
        self.pos = end;
        Ok(u16::from_be_bytes([s[0], s[1]]))
    }

    #[inline]
    fn read_i32(&mut self) -> Result<i32> {
        let end = self
            .pos
            .checked_add(4)
            .ok_or(GluonError::UnexpectedEof { needed: 4 })?;
        let s = self
            .data
            .get(self.pos..end)
            .ok_or_else(|| GluonError::UnexpectedEof {
                needed: end.saturating_sub(self.data.len()),
            })?;
        self.pos = end;
        Ok(i32::from_be_bytes([s[0], s[1], s[2], s[3]]))
    }

    #[inline]
    fn read_bytes(&mut self, len: usize) -> Result<&'a [u8]> {
        let end = self
            .pos
            .checked_add(len)
            .ok_or(GluonError::UnexpectedEof { needed: len })?;
        let s = self
            .data
            .get(self.pos..end)
            .ok_or_else(|| GluonError::UnexpectedEof {
                needed: end.saturating_sub(self.data.len()),
            })?;
        self.pos = end;
        Ok(s)
    }

    #[inline]
    fn skip(&mut self, len: usize) -> Result<()> {
        let end = self
            .pos
            .checked_add(len)
            .ok_or(GluonError::UnexpectedEof { needed: len })?;
        if end > self.data.len() {
            return Err(GluonError::UnexpectedEof {
                needed: end - self.data.len(),
            });
        }
        self.pos = end;
        Ok(())
    }

    #[inline]
    fn read_str_bytes(&mut self) -> Result<&'a [u8]> {
        let len = usize::from(self.read_u16()?);
        self.read_bytes(len)
    }

    fn skip_tag_payload(&mut self, tag_id: u8, depth: usize) -> Result<()> {
        if depth > MAX_NBT_DEPTH {
            return Err(GluonError::Nbt(format!(
                "exceeded max NBT depth {MAX_NBT_DEPTH}"
            )));
        }
        match tag_id {
            1 => self.skip(1),
            2 => self.skip(2),
            3 | 5 => self.skip(4),
            4 | 6 => self.skip(8),
            7 => {
                let len = self.read_i32()?;
                if len < 0 {
                    return Err(GluonError::Nbt(format!("negative byte array len: {len}")));
                }
                self.skip(len as usize)
            }
            8 => {
                let len = usize::from(self.read_u16()?);
                self.skip(len)
            }
            9 => {
                let elem_id = self.read_u8()?;
                let len = self.read_i32()?;
                if len < 0 {
                    return Err(GluonError::Nbt(format!("negative list len: {len}")));
                }
                if elem_id == 0 && len > 0 {
                    return Err(GluonError::Nbt("non-empty TAG_End list".into()));
                }
                for _ in 0..(len as usize) {
                    self.skip_tag_payload(elem_id, depth + 1)?;
                }
                Ok(())
            }
            10 => loop {
                let next_id = self.read_u8()?;
                if next_id == 0 {
                    return Ok(());
                }
                let name_len = usize::from(self.read_u16()?);
                self.skip(name_len)?;
                self.skip_tag_payload(next_id, depth + 1)?;
            },
            11 => {
                let len = self.read_i32()?;
                if len < 0 {
                    return Err(GluonError::Nbt(format!("negative int array len: {len}")));
                }
                let bytes = (len as usize)
                    .checked_mul(4)
                    .ok_or_else(|| GluonError::Nbt("int array overflow".into()))?;
                self.skip(bytes)
            }
            12 => {
                let len = self.read_i32()?;
                if len < 0 {
                    return Err(GluonError::Nbt(format!("negative long array len: {len}")));
                }
                let bytes = (len as usize)
                    .checked_mul(8)
                    .ok_or_else(|| GluonError::Nbt("long array overflow".into()))?;
                self.skip(bytes)
            }
            other => Err(GluonError::Nbt(format!("unknown NBT tag id: {other}"))),
        }
    }
}

/// Selectively extracts vanilla `sections` from a Named-NBT chunk payload into
/// a compact flat binary buffer without allocating a `BTreeMap` for unrelated tags.
///
/// Binary layout (little-endian):
/// - `magic`: `[u8; 4]` = `b"GLFS"`
/// - `section_count`: `u16`
/// - Repeated `section_count` times:
///   - `section_y`: `i8`
///   - `flags`: `u8` (`bit0`: has block_states, `bit1`: has biomes, `bit2`: has BlockLight, `bit3`: has SkyLight)
///   - `block_states_len`: `u32` (raw TAG_Compound payload slice)
///   - `biomes_len`: `u32` (raw TAG_Compound payload slice)
///   - `block_light_len`: `u32` (raw bytes)
///   - `sky_light_len`: `u32` (raw bytes)
///   - concatenated bytes for present fields in that exact order.
pub fn extract_vanilla_sections_flat(nbt_bytes: &[u8]) -> Result<Vec<u8>> {
    let mut cur = SliceCursor::new(nbt_bytes);
    let root_id = cur.read_u8()?;
    if root_id != 10 {
        return Err(GluonError::Nbt(format!(
            "expected root TAG_Compound (10), got {root_id}"
        )));
    }
    // Skip root name.
    let _ = cur.read_str_bytes()?;

    struct SectionSlice<'a> {
        y: i8,
        block_states: &'a [u8],
        biomes: &'a [u8],
        block_light: &'a [u8],
        sky_light: &'a [u8],
    }

    let mut sections: Vec<SectionSlice<'_>> = Vec::new();

    loop {
        let tag_id = cur.read_u8()?;
        if tag_id == 0 {
            break;
        }
        let key = cur.read_str_bytes()?;
        if key == b"sections" && tag_id == 9 {
            let elem_id = cur.read_u8()?;
            let count = cur.read_i32()?;
            if count < 0 {
                return Err(GluonError::Nbt("negative sections list length".into()));
            }
            if elem_id != 10 && count > 0 {
                return Err(GluonError::Nbt(
                    "sections list elements must be TAG_Compound".into(),
                ));
            }
            for _ in 0..(count as usize) {
                let mut y = 0i8;
                let mut block_states: &[u8] = &[];
                let mut biomes: &[u8] = &[];
                let mut block_light: &[u8] = &[];
                let mut sky_light: &[u8] = &[];

                loop {
                    let s_tag = cur.read_u8()?;
                    if s_tag == 0 {
                        break;
                    }
                    let s_key = cur.read_str_bytes()?;
                    match (s_key, s_tag) {
                        (b"Y", 1) => y = cur.read_i8()?,
                        (b"block_states", 10) => {
                            let start = cur.pos;
                            cur.skip_tag_payload(10, 2)?;
                            block_states = &cur.data[start..cur.pos];
                        }
                        (b"biomes", 10) => {
                            let start = cur.pos;
                            cur.skip_tag_payload(10, 2)?;
                            biomes = &cur.data[start..cur.pos];
                        }
                        (b"BlockLight", 7) => {
                            let len = cur.read_i32()?;
                            if len < 0 {
                                return Err(GluonError::Nbt("negative BlockLight length".into()));
                            }
                            block_light = cur.read_bytes(len as usize)?;
                        }
                        (b"SkyLight", 7) => {
                            let len = cur.read_i32()?;
                            if len < 0 {
                                return Err(GluonError::Nbt("negative SkyLight length".into()));
                            }
                            sky_light = cur.read_bytes(len as usize)?;
                        }
                        _ => cur.skip_tag_payload(s_tag, 2)?,
                    }
                }

                sections.push(SectionSlice {
                    y,
                    block_states,
                    biomes,
                    block_light,
                    sky_light,
                });
            }
        } else {
            cur.skip_tag_payload(tag_id, 1)?;
        }
    }

    let count = u16::try_from(sections.len())
        .map_err(|_| GluonError::Nbt("too many sections in chunk".into()))?;
    let mut out = Vec::with_capacity(6 + sections.len() * 64);
    out.extend_from_slice(FLAT_SECTIONS_MAGIC);
    out.extend_from_slice(&count.to_le_bytes());

    for s in sections {
        let mut flags = 0u8;
        if !s.block_states.is_empty() {
            flags |= 0x01;
        }
        if !s.biomes.is_empty() {
            flags |= 0x02;
        }
        if !s.block_light.is_empty() {
            flags |= 0x04;
        }
        if !s.sky_light.is_empty() {
            flags |= 0x08;
        }
        out.push(s.y as u8);
        out.push(flags);
        out.extend_from_slice(&(s.block_states.len() as u32).to_le_bytes());
        out.extend_from_slice(&(s.biomes.len() as u32).to_le_bytes());
        out.extend_from_slice(&(s.block_light.len() as u32).to_le_bytes());
        out.extend_from_slice(&(s.sky_light.len() as u32).to_le_bytes());
        out.extend_from_slice(s.block_states);
        out.extend_from_slice(s.biomes);
        out.extend_from_slice(s.block_light);
        out.extend_from_slice(s.sky_light);
    }

    Ok(out)
}

/// Magic header for GLFS v2 buffers (decoded sections + rest-of-chunk compound).
pub const GLFS_V2_MAGIC: &[u8; 4] = b"GLF2";

const GLFS_MAX_SECTIONS: usize = 1024;
const GLFS_MAX_PALETTE: usize = 65536;
const GLFS_MAX_DATA_LONGS: usize = 8192;
const GLFS_MAX_ENTRY_BYTES: usize = 4096;

impl SliceCursor<'_> {
    #[inline]
    fn read_i64(&mut self) -> Result<i64> {
        let end = self
            .pos
            .checked_add(8)
            .ok_or(GluonError::UnexpectedEof { needed: 8 })?;
        let s = self
            .data
            .get(self.pos..end)
            .ok_or_else(|| GluonError::UnexpectedEof {
                needed: end.saturating_sub(self.data.len()),
            })?;
        self.pos = end;
        Ok(i64::from_be_bytes([
            s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7],
        ]))
    }
}

struct DecodedContainer {
    /// Palette entries as `name` or `name[prop=value,...]` strings.
    palette: Vec<String>,
    /// Packed bit-storage longs (native values), absent for single-entry containers.
    data: Option<Vec<i64>>,
}

struct DecodedSection<'a> {
    y: i8,
    block_states: Option<DecodedContainer>,
    /// Raw TAG_Compound payload (children + TAG_End) of the `biomes` entry;
    /// Java decodes it with the registry-bound vanilla biome codec.
    biomes_payload: &'a [u8],
    block_light: &'a [u8],
    sky_light: &'a [u8],
}

/// Decodes one palette entry compound (`{Name, Properties?}` payload).
fn decode_palette_entry(cur: &mut SliceCursor<'_>) -> Result<String> {
    let mut name: Option<String> = None;
    let mut props: Vec<String> = Vec::new();
    loop {
        let tag_id = cur.read_u8()?;
        if tag_id == 0 {
            break;
        }
        let key = cur.read_str_bytes()?;
        match (key, tag_id) {
            // Vanilla 26.x palette entry name keys: `"Name"` (plain), `"id"`
            // (entries carrying `Properties`), and `""` (global-form entries
            // holding a single string child: `{"": "minecraft:stone"}`).
            (b"Name", 8) | (b"id", 8) => {
                let raw = cur.read_str_bytes()?;
                name = Some(
                    String::from_utf8(raw.to_vec())
                        .map_err(|e| GluonError::Nbt(format!("palette name not utf8: {e}")))?,
                );
            }
            (b"", 8) => {
                let raw = cur.read_str_bytes()?;
                if name.is_none() {
                    name = Some(
                        String::from_utf8(raw.to_vec())
                            .map_err(|e| GluonError::Nbt(format!("palette name not utf8: {e}")))?,
                    );
                }
            }
            (b"Properties", 10) => loop {
                let p_id = cur.read_u8()?;
                if p_id == 0 {
                    break;
                }
                let p_key = cur.read_str_bytes()?;
                if p_id == 8 {
                    let p_val = cur.read_str_bytes()?;
                    let k = String::from_utf8(p_key.to_vec())
                        .map_err(|e| GluonError::Nbt(format!("property key not utf8: {e}")))?;
                    let v = String::from_utf8(p_val.to_vec())
                        .map_err(|e| GluonError::Nbt(format!("property value not utf8: {e}")))?;
                    props.push(format!("{k}={v}"));
                } else {
                    cur.skip_tag_payload(p_id, 5)?;
                }
            },
            _ => cur.skip_tag_payload(tag_id, 4)?,
        }
    }
    let name = name
        .ok_or_else(|| GluonError::Nbt(format!("palette entry without Name (props={props:?})")))?;
    let entry = if props.is_empty() {
        name
    } else {
        format!("{}[{}]", name, props.join(","))
    };
    if entry.len() > GLFS_MAX_ENTRY_BYTES {
        return Err(GluonError::Nbt("palette entry too large".into()));
    }
    Ok(entry)
}

/// Decodes a `block_states`/`biomes` paletted-container compound payload.
fn decode_palette_container(cur: &mut SliceCursor<'_>) -> Result<DecodedContainer> {
    let mut palette: Option<Vec<String>> = None;
    let mut data: Option<Vec<i64>> = None;
    loop {
        let tag_id = cur.read_u8()?;
        if tag_id == 0 {
            break;
        }
        let key = cur.read_str_bytes()?;
        match (key, tag_id) {
            (b"palette", 9) => {
                let elem_id = cur.read_u8()?;
                let count = cur.read_i32()?;
                if count < 0 {
                    return Err(GluonError::Nbt("negative palette length".into()));
                }
                if elem_id == 0 && count > 0 {
                    return Err(GluonError::Nbt(
                        "non-empty palette with TAG_End elements".into(),
                    ));
                }
                if elem_id != 8 && elem_id != 10 && count > 0 {
                    return Err(GluonError::Nbt(
                        "palette elements must be strings or compounds".into(),
                    ));
                }
                let count = count as usize;
                if count > GLFS_MAX_PALETTE {
                    return Err(GluonError::Nbt("palette too large".into()));
                }
                let mut entries = Vec::with_capacity(count);
                for _ in 0..count {
                    // Vanilla 26.x writes palette entries as plain strings
                    // (`"minecraft:bedrock"`, `"name[prop=val,...]"`); older
                    // compound form (`{Name, Properties}`) is also accepted.
                    let entry = if elem_id == 8 {
                        let raw = cur.read_str_bytes()?;
                        let s = String::from_utf8(raw.to_vec())
                            .map_err(|e| GluonError::Nbt(format!("palette entry not utf8: {e}")))?;
                        if s.len() > GLFS_MAX_ENTRY_BYTES {
                            return Err(GluonError::Nbt("palette entry too large".into()));
                        }
                        s
                    } else {
                        decode_palette_entry(cur)?
                    };
                    entries.push(entry);
                }
                palette = Some(entries);
            }
            (b"data", 12) => {
                let count = cur.read_i32()?;
                if count < 0 {
                    return Err(GluonError::Nbt("negative data length".into()));
                }
                let count = count as usize;
                if count > GLFS_MAX_DATA_LONGS {
                    return Err(GluonError::Nbt("container data too large".into()));
                }
                let mut longs = Vec::with_capacity(count);
                for _ in 0..count {
                    longs.push(cur.read_i64()?);
                }
                data = Some(longs);
            }
            _ => cur.skip_tag_payload(tag_id, 4)?,
        }
    }
    let palette =
        palette.ok_or_else(|| GluonError::Nbt("paletted container without palette".into()))?;
    if palette.is_empty() {
        return Err(GluonError::Nbt("empty paletted container palette".into()));
    }
    Ok(DecodedContainer { palette, data })
}

fn write_glfs_container(out: &mut Vec<u8>, container: &DecodedContainer) {
    out.extend_from_slice(&(container.palette.len() as u32).to_le_bytes());
    for entry in &container.palette {
        out.extend_from_slice(&(entry.len() as u16).to_le_bytes());
        out.extend_from_slice(entry.as_bytes());
    }
    match &container.data {
        Some(longs) => {
            out.push(1);
            out.extend_from_slice(&(longs.len() as u32).to_le_bytes());
            for v in longs {
                out.extend_from_slice(&v.to_le_bytes());
            }
        }
        None => out.push(0),
    }
}

/// GLFS v2 extraction: decodes vanilla `sections` into palette/bit-storage form
/// and emits the rest of the chunk compound (with `sections` replaced by an empty
/// list) so Java can parse everything else without touching section subtrees.
///
/// Binary layout (little-endian):
/// - `magic`: `[u8; 4]` = `b"GLF2"`, `section_count`: `u16`
/// - Per section: `y: i8`, `flags: u8` (bit0 block_states, bit1 biomes,
///   bit2 BlockLight, bit3 SkyLight); present containers in flag order
///   (`u32 palette_len`, entries as `u16 len + utf8` `name[prop=val,...]`,
///   `u8 has_data`, optional `u32 long_count + i64 LE` longs); present light
///   arrays as `u32 len + bytes`.
/// - Tail: `rest_len: u32` + rest compound bytes (named TAG_Compound).
pub fn extract_glfs_v2(nbt_bytes: &[u8]) -> Result<Vec<u8>> {
    let mut cur = SliceCursor::new(nbt_bytes);
    let root_id = cur.read_u8()?;
    if root_id != 10 {
        return Err(GluonError::Nbt(format!(
            "expected root TAG_Compound (10), got {root_id}"
        )));
    }
    let root_name = cur.read_str_bytes()?;

    let mut rest: Vec<u8> = Vec::with_capacity(nbt_bytes.len());
    rest.push(10);
    rest.extend_from_slice(&(root_name.len() as u16).to_be_bytes());
    rest.extend_from_slice(root_name);

    let mut sections: Vec<DecodedSection<'_>> = Vec::new();

    loop {
        let entry_start = cur.pos;
        let tag_id = cur.read_u8()?;
        if tag_id == 0 {
            rest.push(0);
            break;
        }
        let key = cur.read_str_bytes()?;
        if key == b"sections" && tag_id == 9 {
            let elem_id = cur.read_u8()?;
            let count = cur.read_i32()?;
            if count < 0 {
                return Err(GluonError::Nbt("negative sections list length".into()));
            }
            if elem_id != 10 && count > 0 {
                return Err(GluonError::Nbt(
                    "sections list elements must be TAG_Compound".into(),
                ));
            }
            if count as usize > GLFS_MAX_SECTIONS {
                return Err(GluonError::Nbt("too many sections in chunk".into()));
            }
            for _ in 0..(count as usize) {
                let mut section = DecodedSection {
                    y: 0,
                    block_states: None,
                    biomes_payload: &[],
                    block_light: &[],
                    sky_light: &[],
                };
                loop {
                    let s_tag = cur.read_u8()?;
                    if s_tag == 0 {
                        break;
                    }
                    let s_key = cur.read_str_bytes()?;
                    match (s_key, s_tag) {
                        (b"Y", 1) => section.y = cur.read_i8()?,
                        (b"block_states", 10) => {
                            section.block_states = Some(decode_palette_container(&mut cur)?);
                        }
                        (b"biomes", 10) => {
                            // Keep the raw compound payload for the vanilla
                            // registry-bound biome codec.
                            let payload_start = cur.pos;
                            cur.skip_tag_payload(10, 2)?;
                            section.biomes_payload = &cur.data[payload_start..cur.pos];
                        }
                        (b"BlockLight", 7) => {
                            let len = cur.read_i32()?;
                            if len < 0 {
                                return Err(GluonError::Nbt("negative BlockLight length".into()));
                            }
                            section.block_light = cur.read_bytes(len as usize)?;
                        }
                        (b"SkyLight", 7) => {
                            let len = cur.read_i32()?;
                            if len < 0 {
                                return Err(GluonError::Nbt("negative SkyLight length".into()));
                            }
                            section.sky_light = cur.read_bytes(len as usize)?;
                        }
                        _ => cur.skip_tag_payload(s_tag, 3)?,
                    }
                }
                sections.push(section);
            }
            // Rest compound gets an empty sections list in place of the payload.
            rest.push(9);
            rest.extend_from_slice(&8u16.to_be_bytes());
            rest.extend_from_slice(b"sections");
            rest.push(10);
            rest.extend_from_slice(&0i32.to_be_bytes());
        } else {
            cur.skip_tag_payload(tag_id, 2)?;
            rest.extend_from_slice(&cur.data[entry_start..cur.pos]);
        }
    }

    let count = u16::try_from(sections.len())
        .map_err(|_| GluonError::Nbt("too many sections in chunk".into()))?;
    let mut out = Vec::with_capacity(10 + rest.len());
    out.extend_from_slice(GLFS_V2_MAGIC);
    out.extend_from_slice(&count.to_le_bytes());
    for s in &sections {
        let mut flags = 0u8;
        if s.block_states.is_some() {
            flags |= 0x01;
        }
        if !s.biomes_payload.is_empty() {
            flags |= 0x02;
        }
        if !s.block_light.is_empty() {
            flags |= 0x04;
        }
        if !s.sky_light.is_empty() {
            flags |= 0x08;
        }
        out.push(s.y as u8);
        out.push(flags);
        if let Some(c) = &s.block_states {
            write_glfs_container(&mut out, c);
        }
        if flags & 0x02 != 0 {
            out.extend_from_slice(&(s.biomes_payload.len() as u32).to_le_bytes());
            out.extend_from_slice(s.biomes_payload);
        }
        if flags & 0x04 != 0 {
            out.extend_from_slice(&(s.block_light.len() as u32).to_le_bytes());
            out.extend_from_slice(s.block_light);
        }
        if flags & 0x08 != 0 {
            out.extend_from_slice(&(s.sky_light.len() as u32).to_le_bytes());
            out.extend_from_slice(s.sky_light);
        }
    }
    out.extend_from_slice(&(rest.len() as u32).to_le_bytes());
    out.extend_from_slice(&rest);
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use bytes::BytesMut;

    #[test]
    fn named_and_network_nbt_roundtrip() {
        let mut root = BTreeMap::new();
        root.insert("DataVersion".into(), NbtTag::Int(4325));
        root.insert("Status".into(), NbtTag::String("minecraft:full".into()));
        let tag = NbtTag::Compound(root);

        let mut buf = BytesMut::new();
        encode_named_nbt("", &tag, &mut buf).unwrap();
        let (name, decoded) = decode_named_nbt(&mut buf).unwrap();
        assert_eq!(name, "");
        assert_eq!(decoded, tag);

        let mut net_buf = BytesMut::new();
        encode_network_nbt(&tag, &mut net_buf).unwrap();
        let net_decoded = decode_network_nbt(&mut net_buf).unwrap();
        assert_eq!(net_decoded, tag);
    }

    #[test]
    fn depth_limit_rejects_nested_bomb() {
        let mut raw = vec![10u8]; // Root Network NBT TAG_Compound
        for _ in 0..(MAX_NBT_DEPTH + 16) {
            raw.push(10); // child TAG_Compound
            raw.extend_from_slice(&1u16.to_be_bytes());
            raw.push(b'a');
        }
        raw.extend(std::iter::repeat_n(0u8, MAX_NBT_DEPTH + 17));
        let mut slice = raw.as_slice();
        assert!(decode_network_nbt(&mut slice).is_err());
    }

    #[test]
    fn extract_vanilla_sections_flat_skips_unrelated_tags() {
        let mut bs = BTreeMap::new();
        bs.insert(
            "palette".into(),
            NbtTag::List(vec![NbtTag::String("minecraft:stone".into())]),
        );
        let mut sec = BTreeMap::new();
        sec.insert("Y".into(), NbtTag::Byte(-4));
        sec.insert("block_states".into(), NbtTag::Compound(bs));
        sec.insert("BlockLight".into(), NbtTag::ByteArray(vec![0x0F; 2048]));

        let mut root = BTreeMap::new();
        root.insert("Heightmaps".into(), NbtTag::LongArray(vec![1234; 37]));
        root.insert("sections".into(), NbtTag::List(vec![NbtTag::Compound(sec)]));

        let mut encoded = BytesMut::new();
        encode_named_nbt("", &NbtTag::Compound(root), &mut encoded).unwrap();

        let flat = extract_vanilla_sections_flat(&encoded).unwrap();
        assert_eq!(&flat[..4], FLAT_SECTIONS_MAGIC);
        let count = u16::from_le_bytes([flat[4], flat[5]]);
        assert_eq!(count, 1);
        assert_eq!(flat[6] as i8, -4);
        let flags = flat[7];
        assert_eq!(flags & 0x05, 0x05); // block_states + BlockLight
        assert_eq!(flags & 0x02, 0x00); // no biomes
        let bl_len = u32::from_le_bytes([flat[16], flat[17], flat[18], flat[19]]);
        assert_eq!(bl_len, 2048);
    }

    #[test]
    fn extract_glfs_v2_decodes_sections_and_rest() {
        let mut props = BTreeMap::new();
        props.insert("facing".into(), NbtTag::String("north".into()));
        props.insert("half".into(), NbtTag::String("bottom".into()));
        let mut e1 = BTreeMap::new();
        e1.insert("Name".into(), NbtTag::String("minecraft:stone".into()));
        let mut e2 = BTreeMap::new();
        e2.insert("Name".into(), NbtTag::String("minecraft:oak_stairs".into()));
        e2.insert("Properties".into(), NbtTag::Compound(props));
        let mut bs = BTreeMap::new();
        bs.insert(
            "palette".into(),
            NbtTag::List(vec![NbtTag::Compound(e1), NbtTag::Compound(e2)]),
        );
        bs.insert(
            "data".into(),
            NbtTag::LongArray(vec![0x0102_0304_0506_0708]),
        );
        let mut biome_entry = BTreeMap::new();
        biome_entry.insert("Name".into(), NbtTag::String("minecraft:plains".into()));
        let mut biomes = BTreeMap::new();
        biomes.insert(
            "palette".into(),
            NbtTag::List(vec![NbtTag::Compound(biome_entry)]),
        );

        let mut sec = BTreeMap::new();
        sec.insert("Y".into(), NbtTag::Byte(-4));
        sec.insert("block_states".into(), NbtTag::Compound(bs));
        sec.insert("biomes".into(), NbtTag::Compound(biomes));
        sec.insert("BlockLight".into(), NbtTag::ByteArray(vec![0x0F; 2048]));

        let mut root = BTreeMap::new();
        root.insert("DataVersion".into(), NbtTag::Int(4325));
        root.insert("sections".into(), NbtTag::List(vec![NbtTag::Compound(sec)]));

        let mut encoded = BytesMut::new();
        encode_named_nbt("", &NbtTag::Compound(root), &mut encoded).unwrap();

        let out = extract_glfs_v2(&encoded).unwrap();
        assert_eq!(&out[..4], GLFS_V2_MAGIC);
        let mut pos = 4usize;
        let rd_u16 = |p: &mut usize| {
            let v = u16::from_le_bytes([out[*p], out[*p + 1]]);
            *p += 2;
            v
        };
        let rd_u32 = |p: &mut usize| {
            let v = u32::from_le_bytes([out[*p], out[*p + 1], out[*p + 2], out[*p + 3]]);
            *p += 4;
            v
        };
        assert_eq!(rd_u16(&mut pos), 1);
        assert_eq!(out[pos] as i8, -4);
        pos += 1;
        assert_eq!(out[pos], 0x07); // block_states + biomes + BlockLight
        pos += 1;
        // block_states container
        assert_eq!(rd_u32(&mut pos), 2);
        let e1_len = rd_u16(&mut pos) as usize;
        assert_eq!(&out[pos..pos + e1_len], b"minecraft:stone");
        pos += e1_len;
        let e2_len = rd_u16(&mut pos) as usize;
        assert_eq!(
            &out[pos..pos + e2_len],
            b"minecraft:oak_stairs[facing=north,half=bottom]"
        );
        pos += e2_len;
        assert_eq!(out[pos], 1); // has_data
        pos += 1;
        assert_eq!(rd_u32(&mut pos), 1);
        let long_bytes: [u8; 8] = out[pos..pos + 8].try_into().unwrap();
        assert_eq!(i64::from_le_bytes(long_bytes), 0x0102_0304_0506_0708);
        pos += 8;
        // biomes: raw compound payload passed through for the vanilla codec.
        let biome_payload_len = rd_u32(&mut pos) as usize;
        let biome_payload = &out[pos..pos + biome_payload_len];
        assert!(
            biome_payload
                .windows(b"minecraft:plains".len())
                .any(|w| w == b"minecraft:plains"),
            "biome payload must retain the biome id"
        );
        pos += biome_payload_len;
        // BlockLight
        assert_eq!(rd_u32(&mut pos), 2048);
        assert!(out[pos..pos + 2048].iter().all(|&b| b == 0x0F));
        pos += 2048;
        // rest compound: DataVersion kept, sections emptied
        let rest_len = rd_u32(&mut pos) as usize;
        assert_eq!(pos + rest_len, out.len());
        let mut rest_buf = BytesMut::from(&out[pos..]);
        let (_, rest_tag) = decode_named_nbt(&mut rest_buf).unwrap();
        let NbtTag::Compound(rest_map) = rest_tag else {
            panic!("rest is not a compound");
        };
        assert_eq!(rest_map.get("DataVersion"), Some(&NbtTag::Int(4325)));
        assert_eq!(rest_map.get("sections"), Some(&NbtTag::List(vec![])));
    }

    #[test]
    fn extract_glfs_v2_string_palettes() {
        // Real vanilla 26.x on-disk form: palette entries are plain strings.
        let mut bs = BTreeMap::new();
        bs.insert(
            "palette".into(),
            NbtTag::List(vec![
                NbtTag::String("minecraft:bedrock".into()),
                NbtTag::String("minecraft:oak_stairs[facing=north,half=bottom]".into()),
            ]),
        );
        bs.insert("data".into(), NbtTag::LongArray(vec![42, -7]));
        let mut biomes = BTreeMap::new();
        biomes.insert(
            "palette".into(),
            NbtTag::List(vec![NbtTag::String("minecraft:taiga".into())]),
        );
        let mut sec = BTreeMap::new();
        sec.insert("Y".into(), NbtTag::Byte(3));
        sec.insert("block_states".into(), NbtTag::Compound(bs));
        sec.insert("biomes".into(), NbtTag::Compound(biomes));
        // (compound-entry form is covered by extract_glfs_v2_decodes_sections_and_rest)

        // Second section: global-form palette entries ({"": "id"} compounds).
        let mut global_entry = BTreeMap::new();
        global_entry.insert("".into(), NbtTag::String("minecraft:dirt".into()));
        let mut bs2 = BTreeMap::new();
        bs2.insert("data".into(), NbtTag::LongArray(vec![7]));
        bs2.insert(
            "palette".into(),
            NbtTag::List(vec![NbtTag::Compound(global_entry)]),
        );
        let mut sec2 = BTreeMap::new();
        sec2.insert("Y".into(), NbtTag::Byte(4));
        sec2.insert("block_states".into(), NbtTag::Compound(bs2));

        let mut root = BTreeMap::new();
        root.insert(
            "sections".into(),
            NbtTag::List(vec![NbtTag::Compound(sec), NbtTag::Compound(sec2)]),
        );

        let mut encoded = BytesMut::new();
        encode_named_nbt("", &NbtTag::Compound(root), &mut encoded).unwrap();
        let out = extract_glfs_v2(&encoded).unwrap();

        let text = String::from_utf8_lossy(&out);
        assert!(text.contains("minecraft:bedrock"), "missing bedrock entry");
        assert!(
            text.contains("minecraft:oak_stairs[facing=north,half=bottom]"),
            "missing stairs entry"
        );
        assert!(text.contains("minecraft:taiga"), "missing biome entry");
        assert!(text.contains("minecraft:dirt"), "missing global-form entry");
    }
}
