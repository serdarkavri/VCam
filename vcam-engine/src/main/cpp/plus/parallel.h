// Work spread over the cores. Items are handed out one by one, so the fast cores of a big.LITTLE
// processor take more of them.
#pragma once

#include <algorithm>
#include <atomic>
#include <thread>
#include <vector>

namespace vcamplus {

inline int threadCount() {
    return std::clamp(static_cast<int>(std::thread::hardware_concurrency()), 1, 8);
}

template <typename F>
void parallelFor(int count, const F &work) {
    const int threads = std::min(threadCount(), count);
    if (threads <= 1) {
        for (int i = 0; i < count; i++) work(i);
        return;
    }
    std::atomic<int> next{0};
    auto run = [&] {
        for (int i = next++; i < count; i = next++) work(i);
    };
    std::vector<std::thread> workers;
    workers.reserve(threads - 1);
    for (int t = 1; t < threads; t++) workers.emplace_back(run);
    run();
    for (auto &w : workers) w.join();
}

}  // namespace vcamplus
