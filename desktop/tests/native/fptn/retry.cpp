#include "ozero_fptn_retry.h"

#include <cassert>
#include <chrono>

int main() {
  using namespace std::chrono_literals;
  using Clock = OzeroFptnRetry::Clock;
  const Clock::time_point start{};
  OzeroFptnRetry retry;

  retry.Reset(start);
  assert(retry.Failed(start + 1s));
  assert(!retry.Failed(start + 2s));

  retry.Reset(start);
  assert(retry.Failed(start + 1s));
  retry.Reset(start + 2s);  // on_connected after a failed attempt
  assert(retry.Failed(start + 3s));
  assert(!retry.Failed(start + 4s));

  retry.Reset(start);
  assert(retry.Failed(start + 59s));
  assert(retry.Failed(start + 60s));  // a new window does not consume an attempt
  assert(retry.Failed(start + 61s));
  assert(!retry.Failed(start + 62s));
}
