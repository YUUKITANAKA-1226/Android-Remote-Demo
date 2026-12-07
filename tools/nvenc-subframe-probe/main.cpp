#define NOMINMAX
#include <nvEncodeAPI.h>

#ifndef _WIN32
#include <dlfcn.h>
#endif

#include <algorithm>
#include <array>
#include <charconv>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <optional>
#include <span>
#include <stdexcept>
#include <string>
#include <string_view>
#include <thread>
#include <vector>

namespace {
using Clock = std::chrono::steady_clock;
using Bytes = std::vector<uint8_t>;
using namespace std::chrono_literals;

#ifdef _WIN32
constexpr auto CudaLibrary = L"nvcuda.dll";
constexpr auto NvencLibrary = L"nvEncodeAPI64.dll";
#else
constexpr auto CudaLibrary = "libcuda.so.1";
constexpr auto NvencLibrary = "libnvidia-encode.so.1";
#endif

class Library {
public:
#ifdef _WIN32
    Library(const wchar_t* name, const char* description)
        : handle_(LoadLibraryExW(name, nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32)) { check(description); }
    ~Library() { FreeLibrary(handle_); }
#else
    Library(const char* name, const char* description)
        : handle_(dlopen(name, RTLD_NOW | RTLD_LOCAL)) { check(description); }
    ~Library() { dlclose(handle_); }
#endif
    Library(const Library&) = delete;
    Library& operator=(const Library&) = delete;

    template <class Function> Function symbol(const char* name) const {
#ifdef _WIN32
        auto address = GetProcAddress(handle_, name);
#else
        auto address = dlsym(handle_, name);
#endif
        if (!address) throw std::runtime_error(std::string("Driver entry point unavailable: ") + name);
        return reinterpret_cast<Function>(address);
    }

private:
    void check(const char* description) const {
        if (!handle_) throw std::runtime_error(std::string("Cannot load ") + description + ". Install the NVIDIA GPU driver.");
    }
#ifdef _WIN32
    HMODULE handle_;
#else
    void* handle_;
#endif
};

void checkCuda(int result, const char* action) {
    if (result != 0) throw std::runtime_error(std::string(action) + " failed (CUDA status " + std::to_string(result) + ")");
}

void checkNvenc(NVENCSTATUS result, const char* action) {
    if (result != NV_ENC_SUCCESS) throw std::runtime_error(std::string(action) + " failed (NVENC status " + std::to_string(result) + ")");
}

class CudaDevice {
public:
    explicit CudaDevice(int index) {
        checkCuda(library_.symbol<int (NVENCAPI *)(unsigned)>("cuInit")(0), "cuInit");
        int device = 0;
        checkCuda(library_.symbol<int (NVENCAPI *)(int*, int)>("cuDeviceGet")(&device, index), "cuDeviceGet");
        char name[256]{};
        checkCuda(library_.symbol<int (NVENCAPI *)(char*, int, int)>("cuDeviceGetName")(name, sizeof(name), device), "cuDeviceGetName");
        std::cerr << "GPU " << index << ": " << name << '\n';
        destroyContext_ = library_.symbol<DestroyContext>("cuCtxDestroy_v2");
        checkCuda(library_.symbol<int (NVENCAPI *)(void**, unsigned, int)>("cuCtxCreate_v2")(&context, 0, device), "cuCtxCreate");
    }
    ~CudaDevice() {
        if (memory_) freeMemory_(memory_);
        if (context) destroyContext_(context);
    }

    void allocate(size_t length) {
        freeMemory_ = library_.symbol<FreeMemory>("cuMemFree_v2");
        upload_ = library_.symbol<Upload>("cuMemcpyHtoD_v2");
        checkCuda(library_.symbol<int (NVENCAPI *)(uint64_t*, size_t)>("cuMemAlloc_v2")(&memory_, length), "cuMemAlloc");
    }
    void upload(std::span<const uint8_t> bytes) const {
        checkCuda(upload_(memory_, bytes.data(), bytes.size()), "cuMemcpyHtoD");
    }
    void* gpuMemory() const { return reinterpret_cast<void*>(static_cast<uintptr_t>(memory_)); }
    void* context = nullptr;

private:
    using DestroyContext = int (NVENCAPI *)(void*);
    using FreeMemory = int (NVENCAPI *)(uint64_t);
    using Upload = int (NVENCAPI *)(uint64_t, const void*, size_t);
    Library library_{CudaLibrary, "the CUDA driver"};
    DestroyContext destroyContext_ = nullptr;
    FreeMemory freeMemory_ = nullptr;
    Upload upload_ = nullptr;
    uint64_t memory_ = 0;
};

struct Options {
    int gpu = 0;
    int width = 1920;
    int height = 1080;
    int fps = 60;
    int mbps = 20;
    int frames = 240;
    int slices = 4;
    bool capsOnly = false;
};

Options readOptions(int argc, char** argv) {
    Options options;
    const struct { std::string_view name; int Options::* field; int min; int max; } arguments[] = {
        {"--gpu", &Options::gpu, 0, 31}, {"--width", &Options::width, 64, 4096},
        {"--height", &Options::height, 64, 2160}, {"--fps", &Options::fps, 1, 240},
        {"--mbps", &Options::mbps, 1, 100}, {"--frames", &Options::frames, 1, 10000},
        {"--slices", &Options::slices, 2, 16}
    };
    for (int i = 1; i < argc; ++i) {
        std::string_view name = argv[i];
        if (name == "--caps-only") { options.capsOnly = true; continue; }
        auto argument = std::ranges::find_if(arguments, [name](const auto& item) { return item.name == name; });
        if (argument == std::end(arguments) || ++i == argc) throw std::runtime_error("Unknown or incomplete option: " + std::string(name));
        std::string_view value = argv[i];
        int number = 0;
        auto parsed = std::from_chars(value.data(), value.data() + value.size(), number);
        if (parsed.ec != std::errc{} || parsed.ptr != value.data() + value.size() || number < argument->min || number > argument->max) {
            throw std::runtime_error("Invalid value for " + std::string(name));
        }
        options.*(argument->field) = number;
    }
    if (options.width % 4 != 0 || options.height % 2 != 0) throw std::runtime_error("Width must be divisible by four and height must be even (NV12).");
    return options;
}

// first_mb_in_slice is the first unsigned Exp-Golomb value in the NAL payload.
std::optional<unsigned> firstMacroblock(std::span<const uint8_t> data) {
    unsigned leadingZeroBits = 0, suffixBits = 0, suffix = 0, zeroBytes = 0;
    bool seenOne = false;
    for (auto byte : data) {
        if (zeroBytes == 2 && byte == 3) { zeroBytes = 0; continue; }
        zeroBytes = byte == 0 ? zeroBytes + 1 : 0;
        for (int i = 7; i >= 0; --i) {
            unsigned bit = (byte >> i) & 1u;
            if (!seenOne) {
                if (bit == 0) {
                    if (++leadingZeroBits > 16) return std::nullopt;
                } else {
                    seenOne = true;
                    if (leadingZeroBits == 0) return 0;
                }
            } else {
                suffix = (suffix << 1) | bit;
                if (++suffixBits == leadingZeroBits) return (1u << leadingZeroBits) - 1 + suffix;
            }
        }
    }
    return std::nullopt;
}

// SPS/PPS, SEI, AUD and filler NAL units do not count as sendable picture data.
std::vector<unsigned> sliceStarts(std::span<const uint8_t> bytes) {
    std::vector<unsigned> starts;
    for (size_t i = 2; i + 1 < bytes.size(); ++i) {
        if (bytes[i - 2] == 0 && bytes[i - 1] == 0 && bytes[i] == 1) {
            unsigned type = bytes[i + 1] & 31u;
            if (type >= 1 && type <= 5) {
                const auto first = firstMacroblock(bytes.subspan(i + 2));
                if (!first) throw std::runtime_error("A coded slice lacks its header; the timing is inconclusive.");
                starts.push_back(*first);
            }
        }
    }
    return starts;
}

double micros(Clock::duration duration) {
    return std::chrono::duration<double, std::micro>(duration).count();
}

struct Snapshot {
    Bytes bytes;
    Clock::time_point observed;
};

struct FrameTiming {
    Clock::time_point submitted;
    Clock::time_point first;
    Clock::time_point full;
    size_t firstBytes;
    size_t fullBytes;
};

bool startsWith(std::span<const uint8_t> bytes, std::span<const uint8_t> prefix) {
    return bytes.size() >= prefix.size() && std::equal(prefix.begin(), prefix.end(), bytes.begin());
}

class Encoder {
public:
    explicit Encoder(void* cudaContext) {
        uint32_t supported = 0;
        checkNvenc(library_.symbol<decltype(&NvEncodeAPIGetMaxSupportedVersion)>("NvEncodeAPIGetMaxSupportedVersion")(&supported),
                   "NvEncodeAPIGetMaxSupportedVersion");
        if (supported < ((NVENCAPI_MAJOR_VERSION << 4) | NVENCAPI_MINOR_VERSION)) {
            throw std::runtime_error("Update the NVIDIA driver or build against an older supported NVENC header.");
        }
        api_.version = NV_ENCODE_API_FUNCTION_LIST_VER;
        checkNvenc(library_.symbol<decltype(&NvEncodeAPICreateInstance)>("NvEncodeAPICreateInstance")(&api_), "NvEncodeAPICreateInstance");
        NV_ENC_OPEN_ENCODE_SESSION_EX_PARAMS parameters{};
        parameters.version = NV_ENC_OPEN_ENCODE_SESSION_EX_PARAMS_VER;
        parameters.apiVersion = NVENCAPI_VERSION;
        parameters.device = cudaContext;
        parameters.deviceType = NV_ENC_DEVICE_TYPE_CUDA;
        checkNvenc(api_.nvEncOpenEncodeSessionEx(&parameters, &session_), "nvEncOpenEncodeSessionEx");
    }
    ~Encoder() {
        if (mapped_) api_.nvEncUnmapInputResource(session_, mapped_);
        if (registered_) api_.nvEncUnregisterResource(session_, registered_);
        for (auto output : outputs_) if (output) api_.nvEncDestroyBitstreamBuffer(session_, output);
        if (session_) api_.nvEncDestroyEncoder(session_);
    }
    Encoder(const Encoder&) = delete;
    Encoder& operator=(const Encoder&) = delete;

    int readbackSupport() const {
        NV_ENC_CAPS_PARAM caps{};
        caps.version = NV_ENC_CAPS_PARAM_VER;
        caps.capsToQuery = NV_ENC_CAPS_SUPPORT_SUBFRAME_READBACK;
        int support = 0;
        checkNvenc(api_.nvEncGetEncodeCaps(session_, NV_ENC_CODEC_H264_GUID, &caps, &support), "nvEncGetEncodeCaps(H.264)");
        return support;
    }

    void initialize(const Options& options, void* input, bool subframe) {
        NV_ENC_PRESET_CONFIG preset{};
        preset.version = NV_ENC_PRESET_CONFIG_VER;
        preset.presetCfg.version = NV_ENC_CONFIG_VER;
        checkNvenc(api_.nvEncGetEncodePresetConfigEx(session_, NV_ENC_CODEC_H264_GUID, NV_ENC_PRESET_P1_GUID,
                    NV_ENC_TUNING_INFO_ULTRA_LOW_LATENCY, &preset), "nvEncGetEncodePresetConfigEx");
        auto& config = preset.presetCfg;
        config.gopLength = options.fps;
        config.frameIntervalP = 1;
        auto& h264 = config.encodeCodecConfig.h264Config;
        h264.idrPeriod = options.fps;
        h264.sliceMode = 3;
        h264.sliceModeData = options.slices;
        config.rcParams.rateControlMode = NV_ENC_PARAMS_RC_CBR;
        config.rcParams.averageBitRate = options.mbps * 1'000'000;
        config.rcParams.maxBitRate = config.rcParams.averageBitRate;
        config.rcParams.vbvBufferSize = config.rcParams.averageBitRate * 2 / options.fps;
        config.rcParams.vbvInitialDelay = config.rcParams.vbvBufferSize;
        config.rcParams.enableLookahead = 0;
        config.rcParams.zeroReorderDelay = 1;

        NV_ENC_INITIALIZE_PARAMS init{};
        init.version = NV_ENC_INITIALIZE_PARAMS_VER;
        init.encodeGUID = NV_ENC_CODEC_H264_GUID;
        init.presetGUID = NV_ENC_PRESET_P1_GUID;
        init.tuningInfo = NV_ENC_TUNING_INFO_ULTRA_LOW_LATENCY;
        init.encodeWidth = init.darWidth = options.width;
        init.encodeHeight = init.darHeight = options.height;
        init.frameRateNum = options.fps;
        init.frameRateDen = 1;
        init.enablePTD = 1;
        init.enableSubFrameWrite = subframe;
        init.encodeConfig = &config;
        checkNvenc(api_.nvEncInitializeEncoder(session_, &init), subframe ? "nvEncInitializeEncoder(subframe)" : "nvEncInitializeEncoder(baseline)");

        NV_ENC_REGISTER_RESOURCE resource{};
        resource.version = NV_ENC_REGISTER_RESOURCE_VER;
        resource.resourceType = NV_ENC_INPUT_RESOURCE_TYPE_CUDADEVICEPTR;
        resource.resourceToRegister = input;
        resource.width = resource.pitch = options.width;
        resource.height = options.height;
        resource.bufferFormat = NV_ENC_BUFFER_FORMAT_NV12;
        resource.bufferUsage = NV_ENC_INPUT_IMAGE;
        checkNvenc(api_.nvEncRegisterResource(session_, &resource), "nvEncRegisterResource");
        registered_ = resource.registeredResource;
        for (auto& handle : outputs_) {
            NV_ENC_CREATE_BITSTREAM_BUFFER buffer{};
            buffer.version = NV_ENC_CREATE_BITSTREAM_BUFFER_VER;
            checkNvenc(api_.nvEncCreateBitstreamBuffer(session_, &buffer), "nvEncCreateBitstreamBuffer");
            handle = buffer.bitstreamBuffer;
        }
    }

    FrameTiming encode(const Options& options, int frame) {
        NV_ENC_MAP_INPUT_RESOURCE mapping{};
        mapping.version = NV_ENC_MAP_INPUT_RESOURCE_VER;
        mapping.registeredResource = registered_;
        checkNvenc(api_.nvEncMapInputResource(session_, &mapping), "nvEncMapInputResource");
        mapped_ = mapping.mappedResource;
        NV_ENC_PIC_PARAMS picture{};
        picture.version = NV_ENC_PIC_PARAMS_VER;
        picture.inputWidth = picture.inputPitch = options.width;
        picture.inputHeight = options.height;
        picture.inputBuffer = mapped_;
        picture.bufferFmt = mapping.mappedBufferFmt;
        picture.outputBitstream = outputs_[static_cast<size_t>(frame) % outputs_.size()];
        picture.pictureStruct = NV_ENC_PIC_STRUCT_FRAME;
        picture.inputTimeStamp = frame;
        picture.codecPicParams.h264PicParams.sliceMode = 3;
        picture.codecPicParams.h264PicParams.sliceModeData = options.slices;
        const auto started = Clock::now();
        checkNvenc(api_.nvEncEncodePicture(session_, &picture), "nvEncEncodePicture");
        auto timing = readFrame(picture.outputBitstream, picture.inputTimeStamp, options.slices, started);
        checkNvenc(api_.nvEncUnmapInputResource(session_, mapped_), "nvEncUnmapInputResource");
        mapped_ = nullptr;
        return timing;
    }

private:
    FrameTiming readFrame(NV_ENC_OUTPUT_PTR output, uint64_t timestamp, int expectedSlices, Clock::time_point started) {
        Bytes collected;
        std::vector<unsigned> starts;
        Clock::time_point firstObserved;
        size_t firstBytes = 0;
        while (Clock::now() - started < 2s) {
            NV_ENC_LOCK_BITSTREAM lock{};
            lock.version = NV_ENC_LOCK_BITSTREAM_VER;
            lock.outputBitstream = output;
            lock.doNotWait = 1;
            const auto result = api_.nvEncLockBitstream(session_, &lock);
            const auto observed = Clock::now();
            if (result == NV_ENC_ERR_LOCK_BUSY || result == NV_ENC_ERR_ENCODER_BUSY) {
                std::this_thread::yield();
                continue;
            }
            checkNvenc(result, "nvEncLockBitstream during readback");
            Snapshot current{{}, observed};
            try {
                if (lock.bitstreamBufferPtr && lock.bitstreamSizeInBytes) {
                    auto data = static_cast<const uint8_t*>(lock.bitstreamBufferPtr);
                    current.bytes.assign(data, data + lock.bitstreamSizeInBytes);
                }
            } catch (...) {
                api_.nvEncUnlockBitstream(session_, output);
                throw;
            }
            checkNvenc(api_.nvEncUnlockBitstream(session_, output), "nvEncUnlockBitstream");

            auto observedStarts = sliceStarts(current.bytes);
            if (observedStarts.empty()) { std::this_thread::yield(); continue; }
            if (lock.outputTimeStamp != timestamp || !std::ranges::is_sorted(observedStarts) ||
                std::ranges::adjacent_find(observedStarts) != observedStarts.end()) {
                throw std::runtime_error("Unexpected frame timestamp or slice order; cannot verify the readback.");
            }
            if (startsWith(current.bytes, collected)) {
                collected = std::move(current.bytes);
                starts = std::move(observedStarts);
            } else if (startsWith(collected, current.bytes)) {
                std::this_thread::yield();
                continue;
            } else if (!starts.empty() && observedStarts.front() > starts.back()) {
                // A driver can expose fresh slices rather than an expanding frame prefix.
                collected.insert(collected.end(), current.bytes.begin(), current.bytes.end());
                starts.insert(starts.end(), observedStarts.begin(), observedStarts.end());
            } else {
                throw std::runtime_error("The driver returned overlapping, non-cumulative slices; the timing is inconclusive.");
            }
            if (starts.front() != 0 || starts.size() > static_cast<size_t>(expectedSlices)) {
                throw std::runtime_error("Unexpected H.264 slice count; cannot verify frame completion.");
            }
            if (firstBytes == 0) {
                firstObserved = current.observed;
                firstBytes = collected.size();
            }
            if (starts.size() == static_cast<size_t>(expectedSlices)) {
                return {started, firstObserved, current.observed, firstBytes, collected.size()};
            }
            std::this_thread::yield();
        }
        throw std::runtime_error("Timed out waiting for all configured H.264 slices; the timing is inconclusive.");
    }

    Library library_{NvencLibrary, "the NVENC driver"};
    NV_ENCODE_API_FUNCTION_LIST api_{};
    void* session_ = nullptr;
    NV_ENC_REGISTERED_PTR registered_ = nullptr;
    NV_ENC_INPUT_PTR mapped_ = nullptr;
    std::array<NV_ENC_OUTPUT_PTR, 4> outputs_{};
};

void fillFrame(Bytes& pixels, const Options& options, int frame) {
    for (int y = 0; y < options.height; ++y) {
        for (int x = 0; x < options.width; ++x) {
            unsigned checker = ((x + frame * 7) / 32) ^ ((y + frame * 3) / 32);
            pixels[static_cast<size_t>(y) * options.width + x] = static_cast<uint8_t>(16 + ((x + y + checker * 31) % 220));
        }
    }
}

double percentile(const std::vector<double>& sorted, double fraction) {
    return sorted[static_cast<size_t>(std::ceil(sorted.size() * fraction)) - 1];
}

void run(CudaDevice& device, const Options& options, bool subframe) {
    const char* mode = subframe ? "subframe" : "baseline";
    constexpr int warmup = 30;
    Encoder encoder(device.context);
    encoder.initialize(options, device.gpuMemory(), subframe);
    Bytes pixels(static_cast<size_t>(options.width) * options.height * 3 / 2, 128);
    const auto interval = std::chrono::duration<double>(1.0 / options.fps);
    const auto start = Clock::now();
    int early = 0;
    Clock::time_point firstMeasured, lastMeasured;
    std::vector<double> headStarts, fullTimes;
    headStarts.reserve(options.frames);
    fullTimes.reserve(options.frames);
    for (int frame = 0; frame < options.frames + warmup; ++frame) {
        fillFrame(pixels, options, frame);
        device.upload(pixels);
        std::this_thread::sleep_until(start + interval * frame);
        auto timing = encoder.encode(options, frame);
        if (frame < warmup) continue;
        if (frame == warmup) firstMeasured = timing.submitted;
        lastMeasured = timing.submitted;
        if (timing.firstBytes < timing.fullBytes) ++early;
        headStarts.push_back(micros(timing.full - timing.first));
        fullTimes.push_back(micros(timing.full - timing.submitted));
        std::cout << mode << ',' << frame - warmup << ',' << micros(timing.first - timing.submitted) << ','
                  << fullTimes.back() << ',' << headStarts.back()
                  << ',' << timing.firstBytes << ',' << timing.fullBytes << '\n';
    }
    std::ranges::sort(headStarts);
    std::ranges::sort(fullTimes);
    std::cerr << std::fixed << std::setprecision(2) << mode << ": smaller first read in " << early << '/' << options.frames
              << " frames, head start p50/p95 " << percentile(headStarts, 0.50) << '/' << percentile(headStarts, 0.95)
              << " us, full frame p50/p95 " << percentile(fullTimes, 0.50) << '/' << percentile(fullTimes, 0.95) << " us";
    if (options.frames > 1) {
        std::cerr << ", submission rate " << (options.frames - 1) * 1'000'000.0 / micros(lastMeasured - firstMeasured) << " fps";
    }
    std::cerr << '\n';
}
}

int main(int argc, char** argv) {
    if (argc > 1 && std::string_view(argv[1]) == "--help") {
        std::cout << "nvenc_subframe_probe [--caps-only] [--gpu 0] [--width 1920] [--height 1080]\n"
                     "                     [--fps 60] [--mbps 20] [--frames 240] [--slices 4]\n";
        return 0;
    }
    try {
        const Options options = readOptions(argc, argv);
        CudaDevice device(options.gpu);
        int support;
        {
            Encoder encoder(device.context);
            support = encoder.readbackSupport();
        }
        std::cerr << "H.264 NV_ENC_CAPS_SUPPORT_SUBFRAME_READBACK=" << support << '\n';
        if (options.capsOnly) return 0;
        if (support != 1) throw std::runtime_error("The driver did not report H.264 subframe readback support.");
        device.allocate(static_cast<size_t>(options.width) * options.height * 3 / 2);
        std::cout << "mode,frame,first_slice_us,full_frame_us,head_start_us,first_bytes,full_bytes\n" << std::fixed << std::setprecision(2);
        run(device, options, false);
        run(device, options, true);
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
