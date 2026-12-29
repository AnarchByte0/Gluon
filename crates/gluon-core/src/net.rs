//! Network helpers: `VarInt`, `zlib-rs` compression, and `AES-128-CFB8` cipher.
//!
//! Adapted from `RadByte/RadCore/src/protocol/{types,codec}.rs` and
//! `RadByte/RadCore/src/security/crypto.rs`.

use std::io::{Read, Write};

use aes::Aes128;
use aes::cipher::{BlockCipherEncrypt, KeyInit};
use bytes::{Buf, BufMut};
use flate2::read::ZlibDecoder;
use flate2::write::ZlibEncoder;
use flate2::{Compress, Compression, Decompress, FlushCompress, FlushDecompress, Status};

use crate::error::{GluonError, Result};

/// Default maximum allowed packet frame size (2 MiB).
pub const DEFAULT_MAX_PACKET_SIZE: usize = 2 * 1024 * 1024;
/// Default maximum allowed uncompressed payload size (8 MiB, zip-bomb cap).
pub const DEFAULT_MAX_UNCOMPRESSED_SIZE: usize = 8 * 1024 * 1024;

/// Minecraft protocol variable-length 32-bit integer (`VarInt`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Default)]
pub struct VarInt(pub i32);

impl VarInt {
    pub const MAX_BYTES: usize = 5;

    pub fn decode(buf: &mut impl Buf) -> Result<Self> {
        if !buf.has_remaining() {
            return Err(GluonError::UnexpectedEof { needed: 1 });
        }
        let first = buf.get_u8();
        if first < 0x80 {
            return Ok(Self(i32::from(first)));
        }
        let mut value = u32::from(first & 0x7F);
        let mut position = 7;
        for _ in 1..Self::MAX_BYTES {
            if !buf.has_remaining() {
                return Err(GluonError::UnexpectedEof { needed: 1 });
            }
            let byte = buf.get_u8();
            value |= u32::from(byte & 0x7F) << position;
            if (byte & 0x80) == 0 {
                return Ok(Self(value as i32));
            }
            position += 7;
        }
        Err(GluonError::VarIntTooLong)
    }

    pub fn encode(self, buf: &mut impl BufMut) {
        let mut value = self.0 as u32;
        loop {
            let mut byte = (value & 0x7F) as u8;
            value >>= 7;
            if value != 0 {
                byte |= 0x80;
            }
            buf.put_u8(byte);
            if value == 0 {
                break;
            }
        }
    }
}

/// Compresses `input` with `zlib-rs` at `level` (0..=9).
pub fn zlib_compress(input: &[u8], level: u32) -> Result<Vec<u8>> {
    let mut encoder = ZlibEncoder::new(Vec::new(), Compression::new(level.min(9)));
    encoder
        .write_all(input)
        .map_err(|e| GluonError::Compression(format!("zlib encode failed: {e}")))?;
    encoder
        .finish()
        .map_err(|e| GluonError::Compression(format!("zlib finish failed: {e}")))
}

/// Decompresses `input` with `zlib-rs`, enforcing `max_uncompressed` zip-bomb cap.
pub fn zlib_decompress(input: &[u8], max_uncompressed: usize) -> Result<Vec<u8>> {
    let mut out = Vec::with_capacity(input.len().saturating_mul(4).min(max_uncompressed));
    ZlibDecoder::new(input)
        .take(max_uncompressed as u64 + 1)
        .read_to_end(&mut out)
        .map_err(|e| GluonError::Compression(format!("zlib decode failed: {e}")))?;
    if out.len() > max_uncompressed {
        return Err(GluonError::Compression(format!(
            "zlib payload exceeds max uncompressed size {max_uncompressed}"
        )));
    }
    Ok(out)
}

/// Zero-allocation slice-to-slice `zlib-rs` compression into `out`.
///
/// Returns `Ok(Some(written))` on success, or `Ok(None)` when `out` is too small.
pub fn zlib_compress_into(input: &[u8], level: u32, out: &mut [u8]) -> Result<Option<usize>> {
    let mut comp = Compress::new(Compression::new(level.min(9)), true);
    let status = comp
        .compress(input, out, FlushCompress::Finish)
        .map_err(|e| GluonError::Compression(format!("zlib encode failed: {e}")))?;
    match status {
        Status::StreamEnd => Ok(Some(comp.total_out() as usize)),
        Status::Ok | Status::BufError => Ok(None),
    }
}

/// Zero-allocation slice-to-slice `zlib-rs` decompression into `out`.
///
/// Returns `Ok(Some(written))` on success, or `Ok(None)` when `out` is too small.
pub fn zlib_decompress_into(
    input: &[u8],
    max_uncompressed: usize,
    out: &mut [u8],
) -> Result<Option<usize>> {
    let cap = out.len().min(max_uncompressed);
    let mut decomp = Decompress::new(true);
    let status = decomp
        .decompress(input, &mut out[..cap], FlushDecompress::Finish)
        .map_err(|e| GluonError::Compression(format!("zlib decode failed: {e}")))?;
    match status {
        Status::StreamEnd => {
            let written = decomp.total_out() as usize;
            if written > max_uncompressed {
                return Err(GluonError::Compression(format!(
                    "zlib payload exceeds max uncompressed size {max_uncompressed}"
                )));
            }
            Ok(Some(written))
        }
        Status::Ok | Status::BufError => {
            if cap >= max_uncompressed {
                Err(GluonError::Compression(format!(
                    "zlib payload exceeds max uncompressed size {max_uncompressed}"
                )))
            } else {
                Ok(None)
            }
        }
    }
}

/// Minecraft `AES-128-CFB8` symmetric stream cipher pair with x86_64 AES-NI fast path.
#[derive(Clone)]
pub struct MinecraftCipher {
    key: [u8; 16],
    aes: Aes128,
    round_keys: [[u8; 16]; 11],
    encrypt_iv: [u8; 16],
    decrypt_iv: [u8; 16],
}

impl MinecraftCipher {
    /// Creates a new cipher where `shared_secret` initializes key and both IVs.
    #[must_use]
    pub fn new(shared_secret: &[u8; 16]) -> Self {
        Self::with_iv(shared_secret, shared_secret)
    }

    /// Creates a new cipher with explicit 16-byte `key` and `iv`.
    #[must_use]
    pub fn with_iv(key: &[u8; 16], iv: &[u8; 16]) -> Self {
        Self {
            key: *key,
            aes: Aes128::new_from_slice(key).expect("16-byte AES-128 key is valid"),
            round_keys: aes128_round_keys(key),
            encrypt_iv: *iv,
            decrypt_iv: *iv,
        }
    }

    /// Encrypts `data` in place, advancing the CFB-8 encrypt register.
    pub fn encrypt(&mut self, data: &mut [u8]) {
        #[cfg(target_arch = "x86_64")]
        {
            if std::is_x86_feature_detected!("aes") && std::is_x86_feature_detected!("sse2") {
                // SAFETY: AES-NI and SSE2 verified at runtime.
                unsafe { encrypt_aesni(&self.round_keys, &mut self.encrypt_iv, data) };
                return;
            }
        }
        self.encrypt_portable(data);
    }

    fn encrypt_portable(&mut self, data: &mut [u8]) {
        let mut iv_u128 = u128::from_be_bytes(self.encrypt_iv);
        for byte in data.iter_mut() {
            let mut block = aes::Block::from(iv_u128.to_be_bytes());
            self.aes.encrypt_block(&mut block);
            let cipher_byte = *byte ^ block[0];
            *byte = cipher_byte;
            iv_u128 = (iv_u128 << 8) | u128::from(cipher_byte);
        }
        self.encrypt_iv = iv_u128.to_be_bytes();
    }

    /// Decrypts `data` in place using 16-block parallel AES keystream generation.
    pub fn decrypt(&mut self, data: &mut [u8]) {
        let (chunks, remainder) = data.as_chunks_mut::<16>();
        for chunk in chunks {
            let c = *chunk;
            let mut blocks: [aes::Block; 16] = core::array::from_fn(|j| {
                let mut b = [0u8; 16];
                let iv_take = 16 - j;
                b[..iv_take].copy_from_slice(&self.decrypt_iv[j..]);
                if j > 0 {
                    b[iv_take..].copy_from_slice(&c[..j]);
                }
                b.into()
            });
            self.aes.encrypt_blocks(&mut blocks);
            for (j, byte) in chunk.iter_mut().enumerate() {
                *byte ^= blocks[j][0];
            }
            self.decrypt_iv = c;
        }
        for byte in remainder {
            let cipher_byte = *byte;
            let mut block = aes::Block::from(self.decrypt_iv);
            self.aes.encrypt_block(&mut block);
            *byte = cipher_byte ^ block[0];
            self.decrypt_iv.copy_within(1..16, 0);
            self.decrypt_iv[15] = cipher_byte;
        }
    }
}

impl Drop for MinecraftCipher {
    fn drop(&mut self) {
        // Volatile writes prevent dead-store elimination of sensitive key material.
        unsafe {
            core::ptr::write_volatile(&mut self.key, [0u8; 16]);
            core::ptr::write_volatile(&mut self.round_keys, [[0u8; 16]; 11]);
            core::ptr::write_volatile(&mut self.encrypt_iv, [0u8; 16]);
            core::ptr::write_volatile(&mut self.decrypt_iv, [0u8; 16]);
        }
    }
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "aes,sse2")]
unsafe fn encrypt_aesni(round_keys: &[[u8; 16]; 11], iv: &mut [u8; 16], data: &mut [u8]) {
    use core::arch::x86_64::{
        __m128i, _mm_aesenc_si128, _mm_aesenclast_si128, _mm_cvtsi32_si128, _mm_cvtsi128_si32,
        _mm_loadu_si128, _mm_or_si128, _mm_setzero_si128, _mm_slli_si128, _mm_srli_si128,
        _mm_storeu_si128, _mm_xor_si128,
    };

    // SAFETY: Caller verified AES-NI + SSE2; all loads/stores are in-bounds.
    unsafe {
        let mut keys = [_mm_setzero_si128(); 11];
        for (dst, src) in keys.iter_mut().zip(round_keys.iter()) {
            *dst = _mm_loadu_si128(src.as_ptr().cast::<__m128i>());
        }
        let mut block = _mm_loadu_si128(iv.as_ptr().cast::<__m128i>());
        for byte in data.iter_mut() {
            let mut ks = _mm_xor_si128(block, keys[0]);
            for key in &keys[1..10] {
                ks = _mm_aesenc_si128(ks, *key);
            }
            ks = _mm_aesenclast_si128(ks, keys[10]);
            let cipher_byte = *byte ^ (_mm_cvtsi128_si32(ks) as u8);
            *byte = cipher_byte;
            block = _mm_srli_si128::<1>(block);
            block = _mm_or_si128(
                block,
                _mm_slli_si128::<15>(_mm_cvtsi32_si128(i32::from(cipher_byte))),
            );
        }
        _mm_storeu_si128(iv.as_mut_ptr().cast::<__m128i>(), block);
    }
}

fn aes128_round_keys(key: &[u8; 16]) -> [[u8; 16]; 11] {
    const RCON: [u8; 10] = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36];
    let mut words = [[0u8; 4]; 44];
    for (word, chunk) in words.iter_mut().take(4).zip(key.as_chunks::<4>().0) {
        word.copy_from_slice(chunk);
    }
    for i in 4..44 {
        let mut temp = words[i - 1];
        if i % 4 == 0 {
            temp = [temp[1], temp[2], temp[3], temp[0]];
            for byte in &mut temp {
                *byte = AES_SBOX[*byte as usize];
            }
            temp[0] ^= RCON[i / 4 - 1];
        }
        let prev = words[i - 4];
        words[i] = [
            prev[0] ^ temp[0],
            prev[1] ^ temp[1],
            prev[2] ^ temp[2],
            prev[3] ^ temp[3],
        ];
    }
    let mut round_keys = [[0u8; 16]; 11];
    for (round, round_key) in round_keys.iter_mut().enumerate() {
        for (chunk, word) in round_key
            .as_chunks_mut::<4>()
            .0
            .iter_mut()
            .zip(&words[round * 4..round * 4 + 4])
        {
            chunk.copy_from_slice(word);
        }
    }
    round_keys
}

const AES_SBOX: [u8; 256] = [
    0x63, 0x7C, 0x77, 0x7B, 0xF2, 0x6B, 0x6F, 0xC5, 0x30, 0x01, 0x67, 0x2B, 0xFE, 0xD7, 0xAB, 0x76,
    0xCA, 0x82, 0xC9, 0x7D, 0xFA, 0x59, 0x47, 0xF0, 0xAD, 0xD4, 0xA2, 0xAF, 0x9C, 0xA4, 0x72, 0xC0,
    0xB7, 0xFD, 0x93, 0x26, 0x36, 0x3F, 0xF7, 0xCC, 0x34, 0xA5, 0xE5, 0xF1, 0x71, 0xD8, 0x31, 0x15,
    0x04, 0xC7, 0x23, 0xC3, 0x18, 0x96, 0x05, 0x9A, 0x07, 0x12, 0x80, 0xE2, 0xEB, 0x27, 0xB2, 0x75,
    0x09, 0x83, 0x2C, 0x1A, 0x1B, 0x6E, 0x5A, 0xA0, 0x52, 0x3B, 0xD6, 0xB3, 0x29, 0xE3, 0x2F, 0x84,
    0x53, 0xD1, 0x00, 0xED, 0x20, 0xFC, 0xB1, 0x5B, 0x6A, 0xCB, 0xBE, 0x39, 0x4A, 0x4C, 0x58, 0xCF,
    0xD0, 0xEF, 0xAA, 0xFB, 0x43, 0x4D, 0x33, 0x85, 0x45, 0xF9, 0x02, 0x7F, 0x50, 0x3C, 0x9F, 0xA8,
    0x51, 0xA3, 0x40, 0x8F, 0x92, 0x9D, 0x38, 0xF5, 0xBC, 0xB6, 0xDA, 0x21, 0x10, 0xFF, 0xF3, 0xD2,
    0xCD, 0x0C, 0x13, 0xEC, 0x5F, 0x97, 0x44, 0x17, 0xC4, 0xA7, 0x7E, 0x3D, 0x64, 0x5D, 0x19, 0x73,
    0x60, 0x81, 0x4F, 0xDC, 0x22, 0x2A, 0x90, 0x88, 0x46, 0xEE, 0xB8, 0x14, 0xDE, 0x5E, 0x0B, 0xDB,
    0xE0, 0x32, 0x3A, 0x0A, 0x49, 0x06, 0x24, 0x5C, 0xC2, 0xD3, 0xAC, 0x62, 0x91, 0x95, 0xE4, 0x79,
    0xE7, 0xC8, 0x37, 0x6D, 0x8D, 0xD5, 0x4E, 0xA9, 0x6C, 0x56, 0xF4, 0xEA, 0x65, 0x7A, 0xAE, 0x08,
    0xBA, 0x78, 0x25, 0x2E, 0x1C, 0xA6, 0xB4, 0xC6, 0xE8, 0xDD, 0x74, 0x1F, 0x4B, 0xBD, 0x8B, 0x8A,
    0x70, 0x3E, 0xB5, 0x66, 0x48, 0x03, 0xF6, 0x0E, 0x61, 0x35, 0x57, 0xB9, 0x86, 0xC1, 0x1D, 0x9E,
    0xE1, 0xF8, 0x98, 0x11, 0x69, 0xD9, 0x8E, 0x94, 0x9B, 0x1E, 0x87, 0xE9, 0xCE, 0x55, 0x28, 0xDF,
    0x8C, 0xA1, 0x89, 0x0D, 0xBF, 0xE6, 0x42, 0x68, 0x41, 0x99, 0x2D, 0x0F, 0xB0, 0x54, 0xBB, 0x16,
];

#[cfg(test)]
mod tests {
    use super::*;
    use bytes::BytesMut;

    #[test]
    fn varint_and_zlib_roundtrip() {
        let mut buf = BytesMut::new();
        for &v in &[0, 1, 127, 128, 300, -1, i32::MAX, i32::MIN] {
            buf.clear();
            VarInt(v).encode(&mut buf);
            assert_eq!(VarInt::decode(&mut buf).unwrap(), VarInt(v));
        }

        let payload = b"gluon-zlib-rs-payload-".repeat(64);
        let compressed = zlib_compress(&payload, 4).unwrap();
        assert!(compressed.len() < payload.len());
        let restored = zlib_decompress(&compressed, payload.len()).unwrap();
        assert_eq!(restored, payload);
        assert!(zlib_decompress(&compressed, payload.len() - 1).is_err());

        // Zero-allocation slice-to-slice paths
        let mut comp_out = vec![0u8; payload.len() + 64];
        let comp_len = zlib_compress_into(&payload, 4, &mut comp_out)
            .unwrap()
            .unwrap();
        let mut dec_out = vec![0u8; payload.len()];
        let dec_len = zlib_decompress_into(&comp_out[..comp_len], payload.len(), &mut dec_out)
            .unwrap()
            .unwrap();
        assert_eq!(&dec_out[..dec_len], payload.as_slice());
        let mut tiny = [0u8; 4];
        assert!(
            zlib_decompress_into(&comp_out[..comp_len], payload.len(), &mut tiny)
                .unwrap()
                .is_none()
        );
    }

    #[test]
    fn cipher_encrypt_decrypt_roundtrip() {
        let key = [0x5Au8; 16];
        let iv = [0xA5u8; 16];
        let original = b"Hello Minecraft AES-128-CFB8 stream cipher with >16 bytes!".to_vec();
        let mut enc_buf = original.clone();

        let mut enc = MinecraftCipher::new(&key);
        enc.encrypt(&mut enc_buf);
        assert_ne!(enc_buf, original);

        let mut dec = MinecraftCipher::new(&key);
        dec.decrypt(&mut enc_buf);
        assert_eq!(enc_buf, original);

        // Explicit IV variant
        let mut enc2 = MinecraftCipher::with_iv(&key, &iv);
        enc2.encrypt(&mut enc_buf);
        let mut dec2 = MinecraftCipher::with_iv(&key, &iv);
        dec2.decrypt(&mut enc_buf);
        assert_eq!(enc_buf, original);
    }
}
