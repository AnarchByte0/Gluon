//! Generational handle table for safe FFI object lifetimes.
//!
//! Packs `(generation: u32) << 32 | (index: u32)` into a `u64` handle.
//! `Handle::INVALID` is `0`. Generations are strictly non-zero and increment
//! on every removal/clear, preventing ABA / use-after-free bugs across FFM.

use parking_lot::RwLock;

/// Opaque generational handle safe to pass across C ABI / Java FFM boundaries.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
#[repr(transparent)]
pub struct Handle(pub u64);

impl Handle {
    /// Sentinel value representing no / invalid resource.
    pub const INVALID: Self = Self(0);

    #[inline]
    pub const fn from_parts(generation: u32, index: u32) -> Self {
        Self(((generation as u64) << 32) | (index as u64))
    }

    #[inline]
    pub const fn generation(self) -> u32 {
        (self.0 >> 32) as u32
    }

    #[inline]
    pub const fn index(self) -> u32 {
        self.0 as u32
    }

    #[inline]
    pub const fn is_valid(self) -> bool {
        self.0 != 0 && self.generation() != 0
    }

    #[inline]
    pub const fn raw(self) -> u64 {
        self.0
    }
}

struct Slot<T> {
    generation: u32,
    value: Option<T>,
}

struct SlotVec<T> {
    slots: Vec<Slot<T>>,
    free: Vec<u32>,
    active: usize,
}

impl<T> SlotVec<T> {
    fn new() -> Self {
        Self {
            slots: Vec::new(),
            free: Vec::new(),
            active: 0,
        }
    }

    #[inline]
    fn next_generation(current: u32) -> u32 {
        let next = current.wrapping_add(1);
        if next == 0 { 1 } else { next }
    }
}

/// Thread-safe generational handle table backed by `parking_lot::RwLock`.
pub struct HandleTable<T> {
    inner: RwLock<SlotVec<T>>,
}

impl<T> Default for HandleTable<T> {
    fn default() -> Self {
        Self::new()
    }
}

impl<T> HandleTable<T> {
    /// Creates an empty handle table.
    #[must_use]
    pub fn new() -> Self {
        Self {
            inner: RwLock::new(SlotVec::new()),
        }
    }

    /// Inserts `value` and returns a new unique generational [`Handle`].
    pub fn insert(&self, value: T) -> Handle {
        let mut vec = self.inner.write();
        vec.active += 1;
        if let Some(index) = vec.free.pop() {
            let slot = &mut vec.slots[index as usize];
            debug_assert!(slot.value.is_none());
            let generation = slot.generation;
            slot.value = Some(value);
            Handle::from_parts(generation, index)
        } else {
            let index = vec
                .slots
                .len()
                .try_into()
                .expect("handle table exceeded u32::MAX slots");
            let generation = 1u32;
            vec.slots.push(Slot {
                generation,
                value: Some(value),
            });
            Handle::from_parts(generation, index)
        }
    }

    /// Runs `f` with a shared reference to the value identified by `handle`,
    /// returning `None` if the handle is invalid or stale.
    pub fn with_ref<R>(&self, handle: Handle, f: impl FnOnce(&T) -> R) -> Option<R> {
        if !handle.is_valid() {
            return None;
        }
        let vec = self.inner.read();
        let slot = vec.slots.get(handle.index() as usize)?;
        if slot.generation != handle.generation() {
            return None;
        }
        slot.value.as_ref().map(f)
    }

    /// Runs `f` with a mutable reference to the value identified by `handle`,
    /// returning `None` if the handle is invalid or stale.
    pub fn with_mut<R>(&self, handle: Handle, f: impl FnOnce(&mut T) -> R) -> Option<R> {
        if !handle.is_valid() {
            return None;
        }
        let mut vec = self.inner.write();
        let slot = vec.slots.get_mut(handle.index() as usize)?;
        if slot.generation != handle.generation() {
            return None;
        }
        slot.value.as_mut().map(f)
    }

    /// Removes and returns the value identified by `handle`, bumping the slot's
    /// generation so stale copies of `handle` can never resolve again.
    pub fn remove(&self, handle: Handle) -> Option<T> {
        if !handle.is_valid() {
            return None;
        }
        let mut vec = self.inner.write();
        let idx = handle.index() as usize;
        let slot = vec.slots.get_mut(idx)?;
        if slot.generation != handle.generation() {
            return None;
        }
        let removed = slot.value.take()?;
        slot.generation = SlotVec::<T>::next_generation(slot.generation);
        vec.free.push(handle.index());
        vec.active = vec.active.saturating_sub(1);
        Some(removed)
    }

    /// Retains only entries matching `pred`. Removed entries have their slot
    /// generation bumped and are returned via count.
    pub fn retain(&self, mut pred: impl FnMut(&T) -> bool) -> usize {
        let mut vec = self.inner.write();
        let mut removed = 0usize;
        let len = vec.slots.len();
        for i in 0..len {
            let drop_it = match vec.slots[i].value.as_ref() {
                Some(v) => !pred(v),
                None => false,
            };
            if drop_it {
                vec.slots[i].value = None;
                vec.slots[i].generation = SlotVec::<T>::next_generation(vec.slots[i].generation);
                vec.free.push(i as u32);
                vec.active = vec.active.saturating_sub(1);
                removed += 1;
            }
        }
        removed
    }

    /// Collects up to `max` handles whose entries satisfy `pred`.
    pub fn collect_handles(&self, max: usize, mut pred: impl FnMut(&T) -> bool) -> Vec<Handle> {
        if max == 0 {
            return Vec::new();
        }
        let vec = self.inner.read();
        let mut out = Vec::new();
        for (i, slot) in vec.slots.iter().enumerate() {
            if let Some(ref v) = slot.value
                && pred(v)
            {
                out.push(Handle::from_parts(slot.generation, i as u32));
                if out.len() >= max {
                    break;
                }
            }
        }
        out
    }

    /// Removes every entry and bumps all occupied slot generations.
    pub fn clear(&self) {
        let mut vec = self.inner.write();
        let len = vec.slots.len();
        for i in 0..len {
            if vec.slots[i].value.take().is_some() {
                vec.slots[i].generation = SlotVec::<T>::next_generation(vec.slots[i].generation);
                vec.free.push(i as u32);
            }
        }
        vec.active = 0;
    }

    /// Number of currently live entries.
    #[must_use]
    pub fn len(&self) -> usize {
        self.inner.read().active
    }

    /// Returns `true` when no live entries are stored.
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn handle_aba_safety_and_recycling() {
        let table = HandleTable::new();
        let h1 = table.insert(42u32);
        assert!(h1.is_valid());
        assert_eq!(table.with_ref(h1, |v| *v), Some(42));
        assert_eq!(
            table.with_mut(h1, |v| {
                *v = 99;
                *v
            }),
            Some(99)
        );
        assert_eq!(table.remove(h1), Some(99));
        // Double free / stale read must fail.
        assert_eq!(table.remove(h1), None);
        assert_eq!(table.with_ref(h1, |v| *v), None);

        // Slot is reused with a bumped generation.
        let h2 = table.insert(7u32);
        assert_eq!(h1.index(), h2.index());
        assert_ne!(h1.generation(), h2.generation());
        assert_eq!(table.with_ref(h1, |v| *v), None);
        assert_eq!(table.with_ref(h2, |v| *v), Some(7));

        table.clear();
        assert!(table.is_empty());
        assert_eq!(table.with_ref(h2, |v| *v), None);
    }

    #[test]
    fn retain_filters_and_invalidates_removed() {
        let table = HandleTable::new();
        let a = table.insert(1);
        let b = table.insert(2);
        let c = table.insert(3);
        let dropped = table.retain(|v| v % 2 == 1);
        assert_eq!(dropped, 1);
        assert_eq!(table.len(), 2);
        assert_eq!(table.with_ref(a, |v| *v), Some(1));
        assert_eq!(table.with_ref(b, |v| *v), None);
        assert_eq!(table.with_ref(c, |v| *v), Some(3));
    }
}
