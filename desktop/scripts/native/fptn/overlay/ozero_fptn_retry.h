#pragma once

#include <chrono>
#include <mutex>

// The Android websocket wrapper allows two failures per minute and resets the
// window when a transport actually connects. All methods are thread-safe:
// the connected callback may run on a transport worker.
class OzeroFptnRetry final {
 public:
  using Clock = std::chrono::steady_clock;
  using Time = Clock::time_point;

  void Reset(Time now) {
    const std::lock_guard<std::mutex> lock(mutex_);
    remaining_ = 2;
    start_ = now;
  }

  bool Failed(Time now) {
    const std::lock_guard<std::mutex> lock(mutex_);
    if (now - start_ >= std::chrono::seconds(60)) {
      remaining_ = 2;
      start_ = now;
    } else {
      --remaining_;
    }
    return remaining_ > 0;
  }

 private:
  std::mutex mutex_;
  int remaining_ = 2;
  Time start_{};
};
