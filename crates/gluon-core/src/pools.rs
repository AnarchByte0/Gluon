//! Isolated dual thread-pool discipline for Gluon.
//!
//! - `cpu_pool`: `rayon::ThreadPool` strictly for CPU-bound tasks (`gluon-cpu-*`).
//! - `io_pool`: small bounded OS-thread pool strictly for blocking `.mca` disk I/O (`gluon-io-*`).
//!
//! Blocking I/O is never dispatched onto `rayon` to prevent worker starvation/deadlocks.

use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, SyncSender};
use std::thread::{self, JoinHandle};

use parking_lot::Mutex;
use rayon::{ThreadPool, ThreadPoolBuilder};

use crate::error::{GluonError, Result};

type IoJob = Box<dyn FnOnce() + Send + 'static>;

/// Dual isolated pools + atomic telemetry counters.
pub struct GluonPools {
    cpu_pool: Arc<ThreadPool>,
    cpu_threads: u32,
    io_tx: Option<SyncSender<IoJob>>,
    io_workers: Vec<JoinHandle<()>>,
    io_threads: u32,
    io_read_ops: AtomicU64,
    io_read_nanos: AtomicU64,
}

impl GluonPools {
    /// Creates a new [`GluonPools`] instance.
    ///
    /// Passing `0` chooses safe defaults:
    /// - `cpu_threads`: `(available_parallelism - 2).clamp(1, 16)`
    /// - `io_threads`: `2`
    pub fn new(cpu_threads: u32, io_threads: u32) -> Result<Self> {
        let cpu_count = if cpu_threads == 0 {
            let cores = thread::available_parallelism()
                .map(|n| n.get())
                .unwrap_or(4);
            (cores / 4).clamp(2, 4)
        } else {
            cpu_threads.clamp(1, 64) as usize
        };

        let io_count = if io_threads == 0 {
            1usize
        } else {
            io_threads.clamp(1, 8) as usize
        };

        let cpu_pool = ThreadPoolBuilder::new()
            .num_threads(cpu_count)
            .thread_name(|idx| format!("gluon-cpu-{idx}"))
            .build()
            .map_err(|e| GluonError::Pool(format!("failed to create rayon CPU pool: {e}")))?;

        let (tx, rx) = mpsc::sync_channel::<IoJob>(io_count * 64);
        let shared_rx = Arc::new(Mutex::new(rx));
        let mut io_workers = Vec::with_capacity(io_count);

        for idx in 0..io_count {
            let rx_clone = Arc::clone(&shared_rx);
            let handle = thread::Builder::new()
                .name(format!("gluon-io-{idx}"))
                .spawn(move || {
                    loop {
                        let job = {
                            let guard = rx_clone.lock();
                            guard.recv()
                        };
                        match job {
                            Ok(task) => task(),
                            Err(_) => break,
                        }
                    }
                })
                .map_err(|e| GluonError::Pool(format!("failed to spawn I/O thread {idx}: {e}")))?;
            io_workers.push(handle);
        }

        Ok(Self {
            cpu_pool: Arc::new(cpu_pool),
            cpu_threads: cpu_count as u32,
            io_tx: Some(tx),
            io_workers,
            io_threads: io_count as u32,
            io_read_ops: AtomicU64::new(0),
            io_read_nanos: AtomicU64::new(0),
        })
    }

    /// Reference to the CPU-bound `rayon::ThreadPool`.
    #[inline]
    pub fn cpu(&self) -> &ThreadPool {
        &self.cpu_pool
    }

    /// Cloned `Arc` handle to the CPU-bound `rayon::ThreadPool` for dual-pool pipelines.
    #[inline]
    pub fn cpu_arc(&self) -> Arc<ThreadPool> {
        Arc::clone(&self.cpu_pool)
    }

    /// Submits a blocking I/O job to the dedicated I/O pool.
    pub fn spawn_io<F>(&self, job: F) -> Result<()>
    where
        F: FnOnce() + Send + 'static,
    {
        let tx = self
            .io_tx
            .as_ref()
            .ok_or_else(|| GluonError::Pool("I/O pool is shutting down".into()))?;
        tx.send(Box::new(job))
            .map_err(|_| GluonError::Pool("I/O pool queue closed".into()))
    }

    /// Runs a batch of I/O jobs on the dedicated I/O pool (never on `rayon`)
    /// and waits for all results in order.
    pub fn run_io_batch<T: Send + 'static>(
        &self,
        jobs: Vec<Box<dyn FnOnce() -> T + Send + 'static>>,
    ) -> Vec<Result<T>> {
        let len = jobs.len();
        if len == 0 {
            return Vec::new();
        }
        let (res_tx, res_rx) = mpsc::channel();
        let mut results: Vec<Option<T>> = std::iter::repeat_with(|| None).take(len).collect();
        let mut dispatched = 0usize;

        for (idx, job) in jobs.into_iter().enumerate() {
            let tx_clone = res_tx.clone();
            if self
                .spawn_io(move || {
                    let val = job();
                    let _ = tx_clone.send((idx, val));
                })
                .is_ok()
            {
                dispatched += 1;
            }
        }
        drop(res_tx);

        for _ in 0..dispatched {
            if let Ok((idx, val)) = res_rx.recv() {
                results[idx] = Some(val);
            }
        }

        results
            .into_iter()
            .map(|opt| opt.ok_or_else(|| GluonError::Pool("I/O batch job did not complete".into())))
            .collect()
    }

    /// Records a completed disk read operation for `/gluonstats`.
    #[inline]
    pub fn record_io_read(&self, elapsed_nanos: u64) {
        self.io_read_ops.fetch_add(1, Ordering::Relaxed);
        self.io_read_nanos
            .fetch_add(elapsed_nanos, Ordering::Relaxed);
    }

    #[inline]
    pub fn io_read_ops(&self) -> u64 {
        self.io_read_ops.load(Ordering::Relaxed)
    }

    #[inline]
    pub fn io_read_nanos(&self) -> u64 {
        self.io_read_nanos.load(Ordering::Relaxed)
    }

    #[inline]
    pub fn cpu_threads(&self) -> u32 {
        self.cpu_threads
    }

    #[inline]
    pub fn io_threads(&self) -> u32 {
        self.io_threads
    }
}

impl Drop for GluonPools {
    fn drop(&mut self) {
        // Dropping the sender closes the channel so all I/O workers exit cleanly.
        self.io_tx.take();
        for worker in self.io_workers.drain(..) {
            let _ = worker.join();
        }
    }
}
