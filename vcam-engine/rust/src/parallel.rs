//! Splitting work over the CPU cores with scoped threads.

/// Worker threads to use: the cores there are, at most eight.
pub fn threads() -> usize {
    std::thread::available_parallelism().map(|n| n.get()).unwrap_or(4).clamp(1, 8)
}

/// Splits [data], rows of [row_len] items, into about [count] bands of whole rows and runs
/// `work(first_row, band)` on each band in its own thread.
pub fn bands<T, F>(data: &mut [T], row_len: usize, count: usize, work: F)
where
    T: Send,
    F: Fn(usize, &mut [T]) + Sync,
{
    let rows = data.len() / row_len.max(1);
    let per = rows.div_ceil(count.max(1)).max(1);
    std::thread::scope(|scope| {
        for (i, band) in data.chunks_mut(per * row_len).enumerate() {
            let work = &work;
            scope.spawn(move || work(i * per, band));
        }
    });
}
