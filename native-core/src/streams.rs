use super::crypto;
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

type Shared = Arc<Mutex<crypto::Stream>>;
type Table = BTreeMap<i64, Shared>;

#[repr(align(64))]
struct Bank(Mutex<Table>);

const STREAMS_PER_SESSION: usize = 4;
static BANKS: [Bank; 8] = [const { Bank(Mutex::new(BTreeMap::new())) }; 8];
static NEXT: AtomicI64 = AtomicI64::new(1);

fn bank(id: i64) -> &'static Bank {
    let group = (id as usize).wrapping_sub(1) / STREAMS_PER_SESSION;
    &BANKS[group % BANKS.len()]
}

impl Bank {
    fn lock(&self) -> Result<MutexGuard<'_, Table>, &'static str> {
        self.0.lock().map_err(|_| "Cipher store unavailable")
    }
}

pub(super) fn insert(stream: crypto::Stream) -> Result<i64, &'static str> {
    let id = NEXT.fetch_add(1, Ordering::Relaxed);
    let value = Arc::new(Mutex::new(stream));
    bank(id).lock()?.insert(id, value);
    Ok(id)
}

pub(super) fn release(id: i64) {
    if let Ok(mut table) = bank(id).lock() {
        let retired = table.remove(&id);
        if table.is_empty() {
            *table = Table::new();
        }
        drop(table);
        drop(retired);
    }
}

fn lookup(table: &Table, id: i64) -> Result<Shared, &'static str> {
    table.get(&id).cloned().ok_or("Cipher is closed")
}

pub(super) fn apply(id: i64, data: &mut [u8]) -> Result<(), &'static str> {
    let stream = {
        let table = bank(id).lock()?;
        lookup(&table, id)?
    };
    let mut cipher = stream.lock().map_err(|_| "Cipher unavailable")?;
    crypto::apply(&mut cipher, data)
}

fn pair(first: i64, second: i64) -> Result<(Shared, Shared), &'static str> {
    let a = bank(first);
    let b = bank(second);
    let table = a.lock()?;
    let left = lookup(&table, first)?;
    let right = if std::ptr::eq(a, b) {
        lookup(&table, second)?
    } else {
        drop(table);
        let other = b.lock()?;
        lookup(&other, second)?
    };
    Ok((left, right))
}

pub(super) fn apply_pair(
    decrypt: i64,
    encrypt: i64,
    data: &mut [u8],
    middle: impl FnOnce(&[u8]) -> Result<(), &'static str>,
) -> Result<(), &'static str> {
    if decrypt == encrypt {
        return Err("Invalid cipher pair");
    }
    let (a, b) = pair(decrypt.min(encrypt), decrypt.max(encrypt))?;
    let mut first = a.lock().map_err(|_| "Cipher unavailable")?;
    let mut second = b.lock().map_err(|_| "Cipher unavailable")?;
    let (dec, enc) = if decrypt < encrypt {
        (&mut first, &mut second)
    } else {
        (&mut second, &mut first)
    };
    crypto::apply(dec, data)?;
    middle(data)?;
    crypto::apply(enc, data)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn open(key: u8) -> i64 {
        insert(crypto::stream(&[key; 32], &[1; 16]).unwrap()).unwrap()
    }

    #[test]
    fn pairs_across_banks_keep_their_order_and_expire() {
        let handles: Vec<_> = (0..40).map(open).collect();
        let first = handles[0];
        let last = *handles.iter().find(|&&id| !std::ptr::eq(bank(id), bank(first))).unwrap();
        let key = handles.iter().position(|&id| id == last).unwrap() as u8;
        let mut a = crypto::stream(&[0; 32], &[1; 16]).unwrap();
        let mut b = crypto::stream(&[key; 32], &[1; 16]).unwrap();
        let check = |src, dst, dec: &mut crypto::Stream, enc: &mut crypto::Stream| {
            let mut plain = [21u8; 193];
            crypto::apply(dec, &mut plain).unwrap();
            let mut expected = plain;
            crypto::apply(enc, &mut expected).unwrap();
            let mut data = [21u8; 193];
            apply_pair(src, dst, &mut data, |mid| {
                assert_eq!(mid, plain);
                Ok(())
            }).unwrap();
            assert_eq!(data, expected);
        };
        check(first, last, &mut a, &mut b);
        check(last, first, &mut b, &mut a);
        let mut reversed = [4u8; 73];
        assert!(apply_pair(first, first, &mut reversed, |_| Ok(())).is_err());
        release(last);
        assert!(apply_pair(first, last, &mut reversed, |_| Ok(())).is_err());
        assert!(apply(last, &mut reversed).is_err());
        for id in handles { release(id); }
    }

    #[test]
    fn independent_sessions_do_not_hold_the_registry_during_crypto() {
        let one = open(1);
        let two = open(2);
        let mut bytes = [0; 64];
        apply_pair(one, two, &mut bytes, |_| {
            for _ in 0..64 {
                let other = open(3);
                apply(other, &mut [0; 9])?;
                release(other);
            }
            Ok(())
        }).unwrap();
        assert!(pair(one, two).is_ok());
        release(one);
        release(two);
    }
}
