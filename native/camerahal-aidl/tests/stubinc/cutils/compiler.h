#define CAMERA_METADATA_NOEXCEPT
#ifndef likely
#define likely(x) __builtin_expect(!!(x), 1)
#define unlikely(x) __builtin_expect(!!(x), 0)
#endif
#define ANDROID_API __attribute__((visibility("default")))
