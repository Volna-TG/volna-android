use jni::objects::JIntArray;
use jni::JNIEnv;

const LIMIT: usize = 16 * 1024 * 1024;
const FIELDS: usize = 4;
const FULL_INDEX: usize = FIELDS + super::buffer::CHUNK_BYTES / 5 + 2;

#[derive(Clone, Copy, Default)]
pub(super) struct Cursor {
    pub abridged: bool,
    pub remaining: usize,
    pub partial: usize,
    pub header: u32,
}

impl Cursor {
    fn header_len(&self) -> usize {
        if self.abridged && (self.partial == 0 || self.header & 127 != 127) {
            1
        } else {
            4
        }
    }

    fn payload_len(&self) -> usize {
        if !self.abridged {
            (self.header & 0x7fff_ffff) as usize
        } else if self.partial == 1 {
            (self.header & 127) as usize * 4
        } else {
            (self.header >> 8) as usize * 4
        }
    }

    fn scan(mut self, bytes: &[u8], index: &mut [i32]) -> Option<usize> {
        let mut offset = 0;
        let mut used = FIELDS;
        while offset < bytes.len() {
            if self.remaining == 0 {
                let carried = self.partial;
                if carried == 0 && self.abridged && bytes[offset] & 127 != 127 {
                    self.header = bytes[offset] as u32;
                    self.partial = 1;
                    offset += 1;
                } else if carried == 0 && bytes.len() - offset >= 4 {
                    self.header = u32::from_le_bytes(bytes[offset..offset + 4].try_into().ok()?);
                    self.partial = 4;
                    offset += 4;
                } else {
                    while offset < bytes.len() && self.partial < self.header_len() {
                        self.header |= (bytes[offset] as u32) << (self.partial * 8);
                        self.partial += 1;
                        offset += 1;
                    }
                    if self.partial < self.header_len() {
                        break;
                    }
                }
                self.remaining = self.payload_len();
                if self.remaining == 0 || self.remaining > LIMIT - self.partial {
                    if carried != 0 {
                        *index.get_mut(used)? = 0;
                        used += 1;
                    }
                    *index.get_mut(used)? = bytes.len() as i32;
                    used += 1;
                    index[..FIELDS].copy_from_slice(&[-1, 0, 0, (used - FIELDS) as i32]);
                    return Some(used);
                }
                self.partial = 0;
                self.header = 0;
            }
            let take = self.remaining.min(bytes.len() - offset);
            offset += take;
            self.remaining -= take;
            if self.remaining == 0 {
                *index.get_mut(used)? = offset as i32;
                used += 1;
            }
        }
        index[..FIELDS].copy_from_slice(&[
            self.remaining as i32,
            self.partial as i32,
            self.header as i32,
            (used - FIELDS) as i32,
        ]);
        Some(used)
    }

    pub(super) fn write<'local>(
        self,
        env: &mut JNIEnv<'local>,
        bytes: &[u8],
        target: &mut JIntArray<'local>,
        complete: JIntArray<'local>,
    ) -> Result<(), &'static str> {
        if self.remaining == 0 && self.partial == 0 && bytes.len() >= 5 {
            let raw = u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
            let size = if !self.abridged {
                (raw & 0x7fff_ffff) as usize + 4
            } else if raw & 127 == 127 {
                (raw >> 8) as usize * 4 + 4
            } else {
                (raw & 127) as usize * 4 + 1
            };
            if size == bytes.len() {
                *target = complete;
                return Ok(());
            }
        }
        let mut index = [0; 32];
        if let Some(size) = self.scan(bytes, &mut index) {
            return publish(env, target, &index[..size]);
        }
        self.write_dense(env, bytes, target)
    }

    #[inline(never)]
    fn write_dense<'local>(
        self,
        env: &mut JNIEnv<'local>,
        bytes: &[u8],
        target: &mut JIntArray<'local>,
    ) -> Result<(), &'static str> {
        let mut index = [0; FULL_INDEX];
        let size = self.scan(bytes, &mut index).ok_or("Frame index overflow")?;
        publish(env, target, &index[..size])
    }
}

fn publish<'local>(
    env: &mut JNIEnv<'local>,
    target: &mut JIntArray<'local>,
    values: &[i32],
) -> Result<(), &'static str> {
    if values.len() > 8 && env.get_array_length(&*target).map_err(|_| "Missing frame index")? < values.len() as i32 {
        *target = env.new_int_array(values.len().next_power_of_two() as i32)
            .map_err(|_| "Frame index allocation failed")?;
    }
    env.set_int_array_region(&*target, 0, values).map_err(|_| "Frame index write failed")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extended_headers_across_every_split() {
        for abridged in [false, true] {
            for ack in [false, true] {
                let mut header = if abridged { [127, 127, 0, 0] } else { [252, 1, 0, 0] };
                if ack { header[if abridged { 0 } else { 3 }] |= 128; }
                let mut frame = header.to_vec();
                frame.resize(512, 9);
                for at in 1..512 {
                    let mut index = [0; 8];
                    let start = Cursor { abridged, ..Default::default() };
                    assert_eq!(start.scan(&frame[..at], &mut index), Some(4));
                    let next = Cursor { abridged, remaining: index[0] as usize, partial: index[1] as usize, header: index[2] as u32 };
                    assert_eq!(next.scan(&frame[at..], &mut index), Some(5));
                    assert_eq!(&index[..5], &[0, 0, 0, 1, (512 - at) as i32]);
                }
            }
        }
    }

    #[test]
    fn densest_chunk_fits_and_invalid_header_preserves_carry() {
        let mut index = [0; FULL_INDEX];
        let mut bytes = vec![0u8; super::super::buffer::CHUNK_BYTES];
        for i in (1..bytes.len()).step_by(5) { bytes[i] = 1; }
        let start = Cursor { abridged: true, remaining: 1, ..Default::default() };
        let count = start.scan(&bytes, &mut index).unwrap();
        assert_eq!(count, FIELDS + 1 + (bytes.len() - 1) / 5);
        assert_eq!(index[4], 1);
        assert_eq!(index[count - 1], 16381);
        let invalid = Cursor { partial: 3, ..Default::default() };
        assert_eq!(invalid.scan(&[0, 1, 2], &mut index), Some(6));
        assert_eq!(&index[..6], &[-1, 0, 0, 2, 0, 3]);
    }

    #[test]
    fn message_limit_includes_header() {
        let mut index = [0; 5];
        for length in [0, LIMIT - 4, LIMIT - 3, LIMIT, 0x7fff_ffff] {
            let bytes = (length as u32).to_le_bytes();
            assert!(Cursor::default().scan(&bytes, &mut index).is_some());
            assert_eq!(index[0], if length == LIMIT - 4 { length as i32 } else { -1 });
        }
    }
}
