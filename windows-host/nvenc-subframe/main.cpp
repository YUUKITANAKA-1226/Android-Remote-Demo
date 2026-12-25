#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <d3d11.h>
#include <dxgi1_2.h>
#include <wrl/client.h>
#include <nvEncodeAPI.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <io.h>
#include <span>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

using Microsoft::WRL::ComPtr;
using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;

namespace {
const bool traceFrames = [] {
    const char* value = std::getenv("POCKETFIT_FRAME_TRACE");
    return value && std::strcmp(value, "1") == 0;
}();
long long lastOutputTicks = 0;

long long traceTicks() {
    LARGE_INTEGER ticks{};
    QueryPerformanceCounter(&ticks);
    return ticks.QuadPart;
}

constexpr unsigned SliceCount = 4;
constexpr size_t MaxFrameBytes = 4 * 1024 * 1024;
constexpr unsigned First = 1, Last = 2, Keyframe = 4;

void check(HRESULT result, const char* operation) {
    if (FAILED(result)) throw std::runtime_error(std::string(operation) + " failed: " + std::to_string(result));
}

void checkNvenc(NVENCSTATUS result, const char* operation) {
    if (result != NV_ENC_SUCCESS)
        throw std::runtime_error(std::string(operation) + " failed: " + std::to_string(result));
}

int argument(const char* text, int min, int max) {
    const std::string value(text);
    size_t end;
    const int number = std::stoi(value, &end);
    if (end != value.size() || number < min || number > max) throw std::runtime_error("Argument out of range");
    return number;
}

class CaptureClock {
    HANDLE timer = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION,
                                          TIMER_MODIFY_STATE | SYNCHRONIZE);

public:
    ~CaptureClock() { if (timer) CloseHandle(timer); }

    void waitUntil(Clock::time_point deadline) const {
        using WindowsTicks = std::chrono::duration<int64_t, std::ratio<1, 10'000'000>>;
        const auto delay = std::chrono::ceil<WindowsTicks>(deadline - Clock::now()).count();
        if (delay <= 0) return;
        LARGE_INTEGER due{};
        due.QuadPart = -delay;
        if (timer && SetWaitableTimer(timer, &due, 0, nullptr, nullptr, FALSE) &&
            WaitForSingleObject(timer, INFINITE) == WAIT_OBJECT_0) return;
        std::this_thread::sleep_until(deadline);
    }
};

class KeyframeSignal {
    HANDLE event = nullptr;
public:
    KeyframeSignal() {
        const std::wstring name = L"Local\\PocketFitNvencKeyframe." + std::to_wstring(GetCurrentProcessId());
        event = CreateEventW(nullptr, FALSE, FALSE, name.c_str());
    }
    ~KeyframeSignal() { if (event) CloseHandle(event); }
    bool requested() const { return event && WaitForSingleObject(event, 0) == WAIT_OBJECT_0; }
};

class CursorRenderer {
    using D3DCompileFn = HRESULT (WINAPI*)(LPCVOID, SIZE_T, LPCSTR, const D3D_SHADER_MACRO*,
        ID3DInclude*, LPCSTR, LPCSTR, UINT, UINT, ID3DBlob**, ID3DBlob**);

    struct Params {
        int32_t originX;
        int32_t originY;
        int32_t mode;
        int32_t pad;
    };

    HMODULE compilerLib = nullptr;
    ComPtr<ID3D11VertexShader> vertexShader;
    ComPtr<ID3D11PixelShader> pixelShader;
    ComPtr<ID3D11Buffer> constantBuffer;
    ComPtr<ID3D11RasterizerState> rasterizer;
    ComPtr<ID3D11Texture2D> cursorTexture;
    ComPtr<ID3D11ShaderResourceView> cursorSrv;
    std::vector<uint8_t> shapeBuffer;
    std::vector<uint8_t> convertedBgra;
    UINT cursorWidth = 0, cursorHeight = 0;
    int32_t cursorMode = 0;
    bool ready = false;

public:
    ~CursorRenderer() {
        if (compilerLib) FreeLibrary(compilerLib);
    }

    void init(ID3D11Device* device) {
        compilerLib = LoadLibraryExW(L"d3dcompiler_47.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
        if (!compilerLib) return;
        const auto compile = reinterpret_cast<D3DCompileFn>(GetProcAddress(compilerLib, "D3DCompile"));
        if (!compile) return;

        static constexpr char VsSource[] = R"(
float4 main(uint id : SV_VertexID) : SV_Position {
    float2 p = float2((id & 1) ? 1.0 : -1.0, (id & 2) ? -1.0 : 1.0);
    return float4(p, 0.0, 1.0);
}
)";
        static constexpr char PsSource[] = R"(
Texture2D<float4> desktopTex : register(t0);
Texture2D<float4> cursorTex : register(t1);
cbuffer CursorParams : register(b0) {
    int2 cursorOrigin;
    int cursorMode;
    int pad;
};
float4 main(float4 pos : SV_Position) : SV_Target {
    int2 p = int2(pos.xy);
    int2 c = p - cursorOrigin;
    float4 bg = desktopTex.Load(int3(p, 0));
    float4 cur = cursorTex.Load(int3(c, 0));
    if (cursorMode == 0) {
        return float4(lerp(bg.rgb, cur.rgb, cur.a), 1.0);
    }
    if (cur.a < 0.5) {
        return float4(cur.rgb, 1.0);
    }
    uint3 bgU = uint3(round(saturate(bg.rgb) * 255.0));
    uint3 curU = uint3(round(saturate(cur.rgb) * 255.0));
    return float4(float3(bgU ^ curU) / 255.0, 1.0);
}
)";
        ComPtr<ID3DBlob> vsBlob, psBlob, errBlob;
        if (FAILED(compile(VsSource, sizeof(VsSource) - 1, nullptr, nullptr, nullptr, "main", "vs_5_0", 0, 0, &vsBlob, &errBlob)))
            return;
        if (FAILED(compile(PsSource, sizeof(PsSource) - 1, nullptr, nullptr, nullptr, "main", "ps_5_0", 0, 0, &psBlob, &errBlob)))
            return;
        if (FAILED(device->CreateVertexShader(vsBlob->GetBufferPointer(), vsBlob->GetBufferSize(), nullptr, &vertexShader)))
            return;
        if (FAILED(device->CreatePixelShader(psBlob->GetBufferPointer(), psBlob->GetBufferSize(), nullptr, &pixelShader)))
            return;

        D3D11_BUFFER_DESC cb{};
        cb.ByteWidth = sizeof(Params);
        cb.Usage = D3D11_USAGE_DEFAULT;
        cb.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
        if (FAILED(device->CreateBuffer(&cb, nullptr, &constantBuffer))) return;

        D3D11_RASTERIZER_DESC rs{};
        rs.FillMode = D3D11_FILL_SOLID;
        rs.CullMode = D3D11_CULL_NONE;
        rs.DepthClipEnable = FALSE;
        if (FAILED(device->CreateRasterizerState(&rs, &rasterizer))) return;
        ready = true;
    }

    void updateShape(ID3D11Device* device, IDXGIOutputDuplication* duplication, UINT bufferSize) {
        if (!ready || bufferSize == 0) return;
        if (shapeBuffer.size() < bufferSize) shapeBuffer.resize(bufferSize);
        UINT required = 0;
        DXGI_OUTDUPL_POINTER_SHAPE_INFO info{};
        const HRESULT hr = duplication->GetFramePointerShape(bufferSize, shapeBuffer.data(), &required, &info);
        if (FAILED(hr) || info.Width == 0 || info.Height == 0) return;

        UINT w = info.Width;
        UINT h = info.Height;
        const uint8_t* srcData = nullptr;
        UINT srcPitch = 0;
        int32_t mode = 0;

        if (info.Type == DXGI_OUTDUPL_POINTER_SHAPE_TYPE_COLOR) {
            if (static_cast<size_t>(info.Pitch) * h > required) return;
            srcData = shapeBuffer.data();
            srcPitch = info.Pitch;
            mode = 0;
        } else if (info.Type == DXGI_OUTDUPL_POINTER_SHAPE_TYPE_MASKED_COLOR) {
            if (static_cast<size_t>(info.Pitch) * h > required) return;
            srcData = shapeBuffer.data();
            srcPitch = info.Pitch;
            mode = 1;
        } else if (info.Type == DXGI_OUTDUPL_POINTER_SHAPE_TYPE_MONOCHROME) {
            if (h < 2) return;
            h /= 2;
            if (static_cast<size_t>(info.Pitch) * h * 2 > required) return;
            convertedBgra.resize(static_cast<size_t>(w) * h * 4);
            for (UINT y = 0; y < h; ++y) {
                const uint8_t* andRow = shapeBuffer.data() + static_cast<size_t>(y) * info.Pitch;
                const uint8_t* xorRow = shapeBuffer.data() + static_cast<size_t>(y + h) * info.Pitch;
                uint8_t* dst = convertedBgra.data() + static_cast<size_t>(y) * w * 4;
                for (UINT x = 0; x < w; ++x) {
                    const uint8_t mask = static_cast<uint8_t>(0x80u >> (x & 7u));
                    const bool andBit = (andRow[x >> 3] & mask) != 0;
                    const bool xorBit = (xorRow[x >> 3] & mask) != 0;
                    const uint8_t color = xorBit ? 255 : 0;
                    // Mode 1: A=0 overwrites with RGB, A=255 XORs background with RGB.
                    dst[x * 4 + 0] = color;
                    dst[x * 4 + 1] = color;
                    dst[x * 4 + 2] = color;
                    dst[x * 4 + 3] = andBit ? 255 : 0;
                }
            }
            srcData = convertedBgra.data();
            srcPitch = w * 4;
            mode = 1;
        } else {
            return;
        }

        D3D11_TEXTURE2D_DESC desc{};
        desc.Width = w;
        desc.Height = h;
        desc.MipLevels = desc.ArraySize = desc.SampleDesc.Count = 1;
        desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        desc.Usage = D3D11_USAGE_IMMUTABLE;
        desc.BindFlags = D3D11_BIND_SHADER_RESOURCE;
        D3D11_SUBRESOURCE_DATA initData{ srcData, srcPitch, 0 };
        ComPtr<ID3D11Texture2D> nextTex;
        ComPtr<ID3D11ShaderResourceView> nextSrv;
        if (FAILED(device->CreateTexture2D(&desc, &initData, &nextTex))) return;
        if (FAILED(device->CreateShaderResourceView(nextTex.Get(), nullptr, &nextSrv))) return;
        cursorTexture = std::move(nextTex);
        cursorSrv = std::move(nextSrv);
        cursorWidth = w;
        cursorHeight = h;
        cursorMode = mode;
    }

    void draw(ID3D11DeviceContext* context, ID3D11ShaderResourceView* desktopSrv, ID3D11RenderTargetView* targetRtv,
              UINT desktopWidth, UINT desktopHeight, POINT origin) const {
        if (!ready || !cursorSrv || cursorWidth == 0 || cursorHeight == 0) return;
        const int64_t left = std::max<int64_t>(0, origin.x);
        const int64_t top = std::max<int64_t>(0, origin.y);
        const int64_t right = std::min<int64_t>(desktopWidth, static_cast<int64_t>(origin.x) + cursorWidth);
        const int64_t bottom = std::min<int64_t>(desktopHeight, static_cast<int64_t>(origin.y) + cursorHeight);
        if (left >= right || top >= bottom) return;

        const Params params{ static_cast<int32_t>(origin.x), static_cast<int32_t>(origin.y), cursorMode, 0 };
        context->UpdateSubresource(constantBuffer.Get(), 0, nullptr, &params, 0, 0);

        D3D11_VIEWPORT vp{};
        vp.TopLeftX = static_cast<float>(left);
        vp.TopLeftY = static_cast<float>(top);
        vp.Width = static_cast<float>(right - left);
        vp.Height = static_cast<float>(bottom - top);
        vp.MinDepth = 0.0f;
        vp.MaxDepth = 1.0f;

        ID3D11ShaderResourceView* srvs[2] = { desktopSrv, cursorSrv.Get() };
        ID3D11Buffer* cbs[1] = { constantBuffer.Get() };
        ID3D11RenderTargetView* rtvs[1] = { targetRtv };
        context->IASetInputLayout(nullptr);
        context->IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP);
        context->RSSetState(rasterizer.Get());
        context->RSSetViewports(1, &vp);
        context->VSSetShader(vertexShader.Get(), nullptr, 0);
        context->PSSetShader(pixelShader.Get(), nullptr, 0);
        context->PSSetShaderResources(0, 2, srvs);
        context->PSSetConstantBuffers(0, 1, cbs);
        context->OMSetBlendState(nullptr, nullptr, 0xFFFFFFFFu);
        context->OMSetRenderTargets(1, rtvs, nullptr);
        context->Draw(4, 0);

        ID3D11ShaderResourceView* nullSrvs[2] = { nullptr, nullptr };
        ID3D11RenderTargetView* nullRtvs[1] = { nullptr };
        context->PSSetShaderResources(0, 2, nullSrvs);
        context->OMSetRenderTargets(1, nullRtvs, nullptr);
    }
};

class DesktopCapture {
    ComPtr<ID3D11DeviceContext> context;
    ComPtr<IDXGIOutputDuplication> duplication;
    ComPtr<ID3D11VideoDevice> videoDevice;
    ComPtr<ID3D11VideoContext> videoContext;
    ComPtr<ID3D11VideoProcessorEnumerator> enumerator;
    ComPtr<ID3D11VideoProcessor> processor;
    ComPtr<ID3D11VideoProcessorInputView> inputView;
    ComPtr<ID3D11VideoProcessorOutputView> outputView;
    ComPtr<ID3D11Texture2D> desktopTexture;
    ComPtr<ID3D11ShaderResourceView> desktopSrv;
    ComPtr<ID3D11Texture2D> composedTexture;
    ComPtr<ID3D11RenderTargetView> composedRtv;
    CursorRenderer cursor;
    UINT desktopWidth = 0, desktopHeight = 0;
    bool hasDesktop = false;
    bool drawCursor = true;
    bool pointerVisible = false;
    POINT pointerPos{ 0, 0 };

    void composeOutput() {
        context->CopyResource(composedTexture.Get(), desktopTexture.Get());
        if (drawCursor && pointerVisible) {
            cursor.draw(context.Get(), desktopSrv.Get(), composedRtv.Get(), desktopWidth, desktopHeight, pointerPos);
        }
        if (processor) {
            D3D11_VIDEO_PROCESSOR_STREAM stream{};
            stream.Enable = TRUE;
            stream.pInputSurface = inputView.Get();
            check(videoContext->VideoProcessorBlt(processor.Get(), outputView.Get(), 0, 1, &stream), "VideoProcessorBlt");
        }
    }

public:
    ComPtr<ID3D11Device> device;
    ComPtr<ID3D11Texture2D> texture;
    NV_ENC_BUFFER_FORMAT format = NV_ENC_BUFFER_FORMAT_ARGB;

    DesktopCapture(int adapterIndex, int outputIndex, int width, int height, int fps, bool drawCursor = true) : drawCursor(drawCursor) {
        ComPtr<IDXGIFactory1> factory;
        check(CreateDXGIFactory1(IID_PPV_ARGS(&factory)), "CreateDXGIFactory1");
        ComPtr<IDXGIAdapter1> adapter;
        check(factory->EnumAdapters1(adapterIndex, &adapter), "EnumAdapters1");
        DXGI_ADAPTER_DESC1 adapterDesc{};
        check(adapter->GetDesc1(&adapterDesc), "GetDesc1");
        if (adapterDesc.VendorId != 0x10DE) throw std::runtime_error("Display output is not on an NVIDIA adapter");
        ComPtr<IDXGIOutput> output;
        check(adapter->EnumOutputs(outputIndex, &output), "EnumOutputs");
        ComPtr<IDXGIOutput1> output1;
        check(output.As(&output1), "IDXGIOutput1");
        check(D3D11CreateDevice(adapter.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, D3D11_CREATE_DEVICE_BGRA_SUPPORT |
            D3D11_CREATE_DEVICE_VIDEO_SUPPORT, nullptr, 0, D3D11_SDK_VERSION, &device, nullptr, &context), "D3D11CreateDevice");
        check(output1->DuplicateOutput(device.Get(), &duplication), "DuplicateOutput");
        DXGI_OUTDUPL_DESC desktop{};
        duplication->GetDesc(&desktop);
        if (desktop.Rotation != DXGI_MODE_ROTATION_IDENTITY || desktop.ModeDesc.Format != DXGI_FORMAT_B8G8R8A8_UNORM)
            throw std::runtime_error("Display rotation or format requires FFmpeg");

        desktopWidth = desktop.ModeDesc.Width;
        desktopHeight = desktop.ModeDesc.Height;

        D3D11_TEXTURE2D_DESC desktopDesc{};
        desktopDesc.Width = desktopWidth;
        desktopDesc.Height = desktopHeight;
        desktopDesc.MipLevels = desktopDesc.ArraySize = desktopDesc.SampleDesc.Count = 1;
        desktopDesc.Format = desktop.ModeDesc.Format;
        desktopDesc.BindFlags = D3D11_BIND_SHADER_RESOURCE;
        check(device->CreateTexture2D(&desktopDesc, nullptr, &desktopTexture), "Create desktop copy texture");
        check(device->CreateShaderResourceView(desktopTexture.Get(), nullptr, &desktopSrv), "Create desktop SRV");
        cursor.init(device.Get());

        const bool scale = desktopWidth != static_cast<UINT>(width) ||
                           desktopHeight != static_cast<UINT>(height);
        D3D11_TEXTURE2D_DESC target{};
        target.Width = width;
        target.Height = height;
        target.MipLevels = target.ArraySize = target.SampleDesc.Count = 1;
        target.Format = scale ? DXGI_FORMAT_NV12 : DXGI_FORMAT_B8G8R8A8_UNORM;
        target.BindFlags = D3D11_BIND_RENDER_TARGET;
        check(device->CreateTexture2D(&target, nullptr, &texture), "Create encoder texture");

        if (!scale) {
            composedTexture = texture;
            check(device->CreateRenderTargetView(composedTexture.Get(), nullptr, &composedRtv), "Create composed RTV");
            return;
        }

        D3D11_TEXTURE2D_DESC composedDesc = desktopDesc;
        composedDesc.BindFlags = D3D11_BIND_RENDER_TARGET;
        check(device->CreateTexture2D(&composedDesc, nullptr, &composedTexture), "Create scaler input texture");
        check(device->CreateRenderTargetView(composedTexture.Get(), nullptr, &composedRtv), "Create scaler input RTV");

        format = NV_ENC_BUFFER_FORMAT_NV12;
        check(device.As(&videoDevice), "ID3D11VideoDevice");
        check(context.As(&videoContext), "ID3D11VideoContext");
        D3D11_VIDEO_PROCESSOR_CONTENT_DESC content{};
        content.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
        content.InputFrameRate = content.OutputFrameRate = {static_cast<UINT>(fps), 1};
        content.InputWidth = desktopWidth;
        content.InputHeight = desktopHeight;
        content.OutputWidth = target.Width;
        content.OutputHeight = target.Height;
        content.Usage = D3D11_VIDEO_USAGE_OPTIMAL_SPEED;
        check(videoDevice->CreateVideoProcessorEnumerator(&content, &enumerator), "CreateVideoProcessorEnumerator");
        check(videoDevice->CreateVideoProcessor(enumerator.Get(), 0, &processor), "CreateVideoProcessor");
        videoContext->VideoProcessorSetStreamAutoProcessingMode(processor.Get(), 0, FALSE);
        const RECT sourceRect{0, 0, static_cast<LONG>(desktopWidth), static_cast<LONG>(desktopHeight)};
        const RECT targetRect{0, 0, width, height};
        videoContext->VideoProcessorSetStreamSourceRect(processor.Get(), 0, TRUE, &sourceRect);
        videoContext->VideoProcessorSetStreamDestRect(processor.Get(), 0, TRUE, &targetRect);
        D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC inView{};
        inView.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
        check(videoDevice->CreateVideoProcessorInputView(composedTexture.Get(), enumerator.Get(), &inView, &inputView),
              "CreateVideoProcessorInputView");
        D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC outView{};
        outView.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
        check(videoDevice->CreateVideoProcessorOutputView(texture.Get(), enumerator.Get(), &outView, &outputView),
              "CreateVideoProcessorOutputView");
    }

    bool capture(UINT timeoutMs) {
        ComPtr<IDXGIResource> resource;
        DXGI_OUTDUPL_FRAME_INFO info{};
        const auto result = duplication->AcquireNextFrame(timeoutMs, &info, &resource);
        if (result == DXGI_ERROR_WAIT_TIMEOUT) return false;
        check(result, "AcquireNextFrame");
        bool desktopUpdated = false;
        bool mouseUpdated = false;
        try {
            if (!hasDesktop || info.LastPresentTime.QuadPart != 0) {
                ComPtr<ID3D11Texture2D> frame;
                check(resource.As(&frame), "Desktop frame texture");
                context->CopyResource(desktopTexture.Get(), frame.Get());
                hasDesktop = true;
                desktopUpdated = true;
            }
            if (info.LastMouseUpdateTime.QuadPart != 0) {
                pointerVisible = info.PointerPosition.Visible != FALSE;
                pointerPos = info.PointerPosition.Position;
                mouseUpdated = true;
            }
            if (info.PointerShapeBufferSize > 0) {
                cursor.updateShape(device.Get(), duplication.Get(), info.PointerShapeBufferSize);
                mouseUpdated = true;
            }
        } catch (...) {
            duplication->ReleaseFrame();
            throw;
        }
        // Keep an owned texture so the last desktop image can be encoded again when DXGI has no update.
        check(duplication->ReleaseFrame(), "ReleaseFrame");
        if (!hasDesktop) return false;
        if (desktopUpdated || mouseUpdated) composeOutput();
        return desktopUpdated || mouseUpdated;
    }
};

enum class Codec { H264, Hevc, Av1 };

Codec parseCodec(const char* text) {
    const std::string value(text);
    if (value == "h264") return Codec::H264;
    if (value == "hevc") return Codec::Hevc;
    if (value == "av1") return Codec::Av1;
    throw std::runtime_error("Unsupported codec: " + value);
}

const char* codecLabel(Codec codec) {
    switch (codec) {
        case Codec::H264: return "H.264";
        case Codec::Hevc: return "HEVC";
        case Codec::Av1: return "AV1";
    }
    return "unknown";
}

GUID codecGuid(Codec codec) {
    switch (codec) {
        case Codec::H264: return NV_ENC_CODEC_H264_GUID;
        case Codec::Hevc: return NV_ENC_CODEC_HEVC_GUID;
        case Codec::Av1: return NV_ENC_CODEC_AV1_GUID;
    }
    return NV_ENC_CODEC_H264_GUID;
}

// Read the first Exp-Golomb field of a slice NAL (first_mb_in_slice).
int firstMacroblock(std::span<const uint8_t> payload) {
    unsigned leading = 0, remaining = 0, value = 0, zeros = 0;
    bool found = false;
    for (const auto byte : payload) {
        if (zeros == 2 && byte == 3) { zeros = 0; continue; }
        zeros = byte == 0 ? zeros + 1 : 0;
        for (int i = 7; i >= 0; --i) {
            const unsigned bit = (byte >> i) & 1;
            if (!found) {
                if (!bit) {
                    if (++leading > 24) throw std::runtime_error("Invalid slice header");
                    continue;
                }
                found = true;
                remaining = leading;
                value = 1;
            } else {
                value = (value << 1) | bit;
                --remaining;
            }
            if (found && remaining == 0) return static_cast<int>(value - 1);
        }
    }
    throw std::runtime_error("Incomplete slice header");
}

struct SubframeScan {
    std::vector<int> addresses;
    unsigned units = 0;
    bool startsPicture = false;
    bool keyframe = false;
};

SubframeScan scanH264Slices(std::span<const uint8_t> bytes) {
    SubframeScan result;
    for (size_t i = 2; i + 1 < bytes.size(); ++i) {
        if (bytes[i - 2] || bytes[i - 1] || bytes[i] != 1) continue;
        const auto type = bytes[i + 1] & 31;
        if (type < 1 || type > 5) continue;
        result.keyframe |= type == 5;
        const auto address = firstMacroblock(bytes.subspan(i + 2));
        if (!result.addresses.empty() && result.addresses.back() >= address)
            throw std::runtime_error("Unordered NVENC H.264 slices");
        result.addresses.push_back(address);
    }
    result.units = static_cast<unsigned>(result.addresses.size());
    result.startsPicture = !result.addresses.empty() && result.addresses.front() == 0;
    return result;
}

SubframeScan scanHevcSlices(std::span<const uint8_t> bytes) {
    SubframeScan result;
    for (size_t i = 2; i + 3 < bytes.size(); ++i) {
        if (bytes[i - 2] || bytes[i - 1] || bytes[i] != 1) continue;
        const auto type = (bytes[i + 1] >> 1) & 63;
        if (type > 31) continue;
        result.keyframe |= type >= 16 && type <= 21;
        const bool firstSlice = (bytes[i + 3] & 0x80) != 0;
        if (result.units == 0) {
            result.startsPicture = firstSlice;
        } else if (firstSlice) {
            throw std::runtime_error("Unexpected HEVC first slice mid-picture");
        }
        result.units++;
    }
    return result;
}

SubframeScan scanAv1Obus(std::span<const uint8_t> bytes) {
    SubframeScan result;
    size_t pos = 0;
    bool seenHeader = false;
    while (pos < bytes.size()) {
        const uint8_t header = bytes[pos++];
        if ((header & 0x80) != 0) throw std::runtime_error("Invalid AV1 OBU forbidden bit");
        const int type = (header >> 3) & 0x0F;
        const bool hasExt = (header & 0x04) != 0;
        const bool hasSize = (header & 0x02) != 0;
        if (hasExt) {
            if (pos >= bytes.size()) return {};
            pos++;
        }
        if (!hasSize) return {};
        uint64_t size = 0;
        int shift = 0;
        bool terminated = false;
        while (pos < bytes.size() && shift < 56) {
            const uint8_t b = bytes[pos++];
            size |= static_cast<uint64_t>(b & 0x7F) << shift;
            if ((b & 0x80) == 0) { terminated = true; break; }
            shift += 7;
        }
        if (!terminated || size > bytes.size() - pos) return {};
        pos += static_cast<size_t>(size);
        if (type == 1) result.keyframe = true; // OBU_SEQUENCE_HEADER
        if (type == 2 || type == 3 || type == 6) seenHeader = true; // TD, FRAME_HEADER, FRAME
        if (type == 4 || type == 6) result.units++; // OBU_TILE_GROUP or OBU_FRAME
    }
    result.startsPicture = seenHeader && result.units > 0;
    return result;
}

SubframeScan scanSubframes(Codec codec, std::span<const uint8_t> bytes) {
    switch (codec) {
        case Codec::H264: return scanH264Slices(bytes);
        case Codec::Hevc: return scanHevcSlices(bytes);
        case Codec::Av1: return scanAv1Obus(bytes);
    }
    return {};
}

bool beginsWith(std::span<const uint8_t> data, std::span<const uint8_t> prefix) {
    return data.size() >= prefix.size() && std::equal(prefix.begin(), prefix.end(), data.begin());
}

void emit(std::span<const uint8_t> bytes, unsigned flags) {
    if (traceFrames && (flags & Last)) lastOutputTicks = traceTicks();
    const auto size = bytes.size();
    const uint8_t header[] = {static_cast<uint8_t>(size), static_cast<uint8_t>(size >> 8),
        static_cast<uint8_t>(size >> 16), static_cast<uint8_t>(size >> 24), static_cast<uint8_t>(flags)};
    if (fwrite(header, 1, sizeof header, stdout) != sizeof header ||
        fwrite(bytes.data(), 1, size, stdout) != size || fflush(stdout) != 0)
        throw std::runtime_error("Video output pipe closed");
}

class Encoder {
    HMODULE library = LoadLibraryExW(L"nvEncodeAPI64.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
    NV_ENCODE_API_FUNCTION_LIST api{};
    void* session = nullptr;
    NV_ENC_REGISTERED_PTR registered = nullptr;
    NV_ENC_INPUT_PTR mapped = nullptr;
    std::array<NV_ENC_OUTPUT_PTR, 4> outputs{};
    std::vector<uint8_t> collected;
    std::vector<uint8_t> snapshot;
    std::vector<int> addresses;
    Codec codec = Codec::H264;

public:
    ~Encoder() {
        if (mapped) api.nvEncUnmapInputResource(session, mapped);
        if (registered) api.nvEncUnregisterResource(session, registered);
        for (auto output : outputs) if (output) api.nvEncDestroyBitstreamBuffer(session, output);
        if (session) api.nvEncDestroyEncoder(session);
        if (library) FreeLibrary(library);
    }

    void open(auto& input, int width, int height, int fps, int bitrateKbps, Codec selectedCodec, int gopFrames = -1, bool vbr = false) {
        codec = selectedCodec;
        const GUID guid = codecGuid(codec);
        if (!library) throw std::runtime_error("NVIDIA encoder driver unavailable");
        const auto createApi = reinterpret_cast<NVENCSTATUS (NVENCAPI*)(NV_ENCODE_API_FUNCTION_LIST*)>(
            GetProcAddress(library, "NvEncodeAPICreateInstance"));
        if (!createApi) throw std::runtime_error("NVENC API unavailable");
        api.version = NV_ENCODE_API_FUNCTION_LIST_VER;
        checkNvenc(createApi(&api), "NvEncodeAPICreateInstance");
        NV_ENC_OPEN_ENCODE_SESSION_EX_PARAMS open{};
        open.version = NV_ENC_OPEN_ENCODE_SESSION_EX_PARAMS_VER;
        open.apiVersion = NVENCAPI_VERSION;
        open.deviceType = NV_ENC_DEVICE_TYPE_DIRECTX;
        open.device = input.device.Get();
        checkNvenc(api.nvEncOpenEncodeSessionEx(&open, &session), "Open NVENC D3D11 session");
        NV_ENC_CAPS_PARAM caps{};
        caps.version = NV_ENC_CAPS_PARAM_VER;
        caps.capsToQuery = NV_ENC_CAPS_SUPPORT_SUBFRAME_READBACK;
        int supported = 0;
        checkNvenc(api.nvEncGetEncodeCaps(session, guid, &caps, &supported), "Read NVENC capabilities");
        if (!supported)
            throw std::runtime_error(std::string(codecLabel(codec)) + " subframe readback unavailable for this D3D11 device");
        NV_ENC_PRESET_CONFIG preset{};
        preset.version = NV_ENC_PRESET_CONFIG_VER;
        preset.presetCfg.version = NV_ENC_CONFIG_VER;
        checkNvenc(api.nvEncGetEncodePresetConfigEx(session, guid, NV_ENC_PRESET_P1_GUID,
            NV_ENC_TUNING_INFO_ULTRA_LOW_LATENCY, &preset), "Get NVENC preset");
        auto& config = preset.presetCfg;
        const int gop = gopFrames > 0 ? gopFrames : fps;
        config.gopLength = gop;
        config.frameIntervalP = 1;
        if (codec == Codec::H264) {
            auto& h264 = config.encodeCodecConfig.h264Config;
            h264.idrPeriod = gop;
            h264.repeatSPSPPS = 1;
            h264.sliceMode = 3;
            h264.sliceModeData = SliceCount;
        } else if (codec == Codec::Hevc) {
            auto& hevc = config.encodeCodecConfig.hevcConfig;
            hevc.idrPeriod = gop;
            hevc.repeatSPSPPS = 1;
            hevc.sliceMode = 3;
            hevc.sliceModeData = SliceCount;
        } else {
            auto& av1 = config.encodeCodecConfig.av1Config;
            av1.idrPeriod = gop;
            av1.repeatSeqHdr = 1;
            av1.outputAnnexBFormat = 0;
            av1.enableCustomTileConfig = 0;
            av1.numTileColumns = 1;
            av1.numTileRows = SliceCount;
        }
        auto& rc = config.rcParams;
        const uint32_t avgBps = static_cast<uint32_t>(bitrateKbps) * 1'000u;
        if (vbr) {
            const uint32_t maxKbps = std::min(50'000u, std::max(static_cast<uint32_t>(bitrateKbps) * 3u, static_cast<uint32_t>(bitrateKbps) + 1000u));
            rc.rateControlMode = NV_ENC_PARAMS_RC_VBR;
            rc.averageBitRate = avgBps;
            rc.maxBitRate = maxKbps * 1'000u;
            rc.vbvBufferSize = rc.vbvInitialDelay = rc.maxBitRate;
        } else {
            rc.rateControlMode = NV_ENC_PARAMS_RC_CBR;
            rc.averageBitRate = rc.maxBitRate = avgBps;
            rc.vbvBufferSize = rc.vbvInitialDelay = std::max(500'000u, rc.averageBitRate * 2 / fps);
        }
        rc.enableLookahead = 0;
        rc.zeroReorderDelay = 1;
        NV_ENC_INITIALIZE_PARAMS init{};
        init.version = NV_ENC_INITIALIZE_PARAMS_VER;
        init.encodeGUID = guid;
        init.presetGUID = NV_ENC_PRESET_P1_GUID;
        init.tuningInfo = NV_ENC_TUNING_INFO_ULTRA_LOW_LATENCY;
        init.encodeWidth = init.darWidth = width;
        init.encodeHeight = init.darHeight = height;
        init.frameRateNum = fps;
        init.frameRateDen = 1;
        init.enablePTD = init.enableSubFrameWrite = 1;
        if (codec != Codec::H264) init.splitEncodeMode = NV_ENC_SPLIT_DISABLE_MODE;
        init.encodeConfig = &config;
        checkNvenc(api.nvEncInitializeEncoder(session, &init), "Initialize NVENC subframe encoder");
        initial = init;
        active = config;
        initial.encodeConfig = &active;
        NV_ENC_REGISTER_RESOURCE resource{};
        resource.version = NV_ENC_REGISTER_RESOURCE_VER;
        resource.resourceType = NV_ENC_INPUT_RESOURCE_TYPE_DIRECTX;
        resource.resourceToRegister = input.texture.Get();
        resource.width = width;
        resource.height = height;
        resource.bufferFormat = input.format;
        resource.bufferUsage = NV_ENC_INPUT_IMAGE;
        checkNvenc(api.nvEncRegisterResource(session, &resource), "Register NVENC texture");
        registered = resource.registeredResource;
        for (auto& output : outputs) {
            NV_ENC_CREATE_BITSTREAM_BUFFER buffer{};
            buffer.version = NV_ENC_CREATE_BITSTREAM_BUFFER_VER;
            checkNvenc(api.nvEncCreateBitstreamBuffer(session, &buffer), "Create NVENC bitstream buffer");
            output = buffer.bitstreamBuffer;
        }
        collected.reserve(256 * 1024);
        snapshot.reserve(256 * 1024);
        addresses.reserve(SliceCount);
    }

    void encode(uint64_t frame, int width, int height, bool forceKeyframe) {
        NV_ENC_MAP_INPUT_RESOURCE map{};
        map.version = NV_ENC_MAP_INPUT_RESOURCE_VER;
        map.registeredResource = registered;
        checkNvenc(api.nvEncMapInputResource(session, &map), "Map NVENC texture");
        mapped = map.mappedResource;
        NV_ENC_PIC_PARAMS picture{};
        picture.version = NV_ENC_PIC_PARAMS_VER;
        picture.inputWidth = width;
        picture.inputHeight = height;
        picture.inputBuffer = mapped;
        picture.bufferFmt = map.mappedBufferFmt;
        picture.outputBitstream = outputs[frame % outputs.size()];
        picture.pictureStruct = NV_ENC_PIC_STRUCT_FRAME;
        picture.inputTimeStamp = frame;
        if (forceKeyframe)
            picture.encodePicFlags = NV_ENC_PIC_FLAG_FORCEIDR | NV_ENC_PIC_FLAG_OUTPUT_SPSPPS;
        if (codec == Codec::H264) {
            picture.codecPicParams.h264PicParams.sliceMode = 3;
            picture.codecPicParams.h264PicParams.sliceModeData = SliceCount;
        } else if (codec == Codec::Hevc) {
            picture.codecPicParams.hevcPicParams.sliceMode = 3;
            picture.codecPicParams.hevcPicParams.sliceModeData = SliceCount;
        }
        checkNvenc(api.nvEncEncodePicture(session, &picture), "Encode picture");
        readPicture(picture.outputBitstream, frame);
        checkNvenc(api.nvEncUnmapInputResource(session, mapped), "Unmap NVENC texture");
        mapped = nullptr;
    }

private:
    NV_ENC_INITIALIZE_PARAMS initial{};
    NV_ENC_CONFIG active{};

public:
    void changeRate(int bitrateKbps) {
        NV_ENC_CAPS_PARAM caps{};
        caps.version = NV_ENC_CAPS_PARAM_VER;
        caps.capsToQuery = NV_ENC_CAPS_SUPPORT_DYN_BITRATE_CHANGE;
        int supported = 0;
        checkNvenc(api.nvEncGetEncodeCaps(session, initial.encodeGUID, &caps, &supported), "Dynamic bitrate caps");
        if (!supported || !api.nvEncReconfigureEncoder) throw std::runtime_error("Dynamic bitrate unavailable");
        auto candidate = active;
        const uint32_t avgBps = static_cast<uint32_t>(bitrateKbps) * 1'000u;
        if (candidate.rcParams.rateControlMode == NV_ENC_PARAMS_RC_VBR) {
            const uint32_t maxKbps = std::min(50'000u, std::max(static_cast<uint32_t>(bitrateKbps) * 3u, static_cast<uint32_t>(bitrateKbps) + 1000u));
            candidate.rcParams.averageBitRate = avgBps;
            candidate.rcParams.maxBitRate = maxKbps * 1'000u;
        } else {
            candidate.rcParams.averageBitRate = candidate.rcParams.maxBitRate = avgBps;
        }
        NV_ENC_RECONFIGURE_PARAMS request{};
        request.version = NV_ENC_RECONFIGURE_PARAMS_VER;
        request.reInitEncodeParams = initial;
        request.reInitEncodeParams.encodeConfig = &candidate;
        checkNvenc(api.nvEncReconfigureEncoder(session, &request), "Reconfigure bitrate");
        active = candidate;
    }

private:
    void readPicture(NV_ENC_OUTPUT_PTR output, uint64_t timestamp) {
        collected.clear();
        snapshot.clear();
        addresses.clear();
        unsigned totalUnits = 0;
        unsigned emittedParts = 0;
        size_t emittedBytes = 0;
        bool pictureKeyframe = false;
        const bool blockingSubframe = (codec == Codec::Av1);
        const auto deadline = Clock::now() + 500ms;
        while (Clock::now() < deadline) {
            NV_ENC_LOCK_BITSTREAM lock{};
            lock.version = NV_ENC_LOCK_BITSTREAM_VER;
            lock.outputBitstream = output;
            lock.doNotWait = blockingSubframe ? 0 : 1;
            const auto result = api.nvEncLockBitstream(session, &lock);
            if (result == NV_ENC_ERR_LOCK_BUSY || result == NV_ENC_ERR_ENCODER_BUSY) {
                std::this_thread::yield();
                continue;
            }
            checkNvenc(result, "Lock NVENC bitstream");
            const uint32_t hwStatus = lock.hwEncodeStatus;
            const uint64_t outTs = lock.outputTimeStamp;
            const uint32_t bytesReady = lock.bitstreamSizeInBytes;
            bool skipUnchanged = false;
            try {
                if (bytesReady > MaxFrameBytes) throw std::runtime_error("Oversized NVENC bitstream");
                const auto data = static_cast<const uint8_t*>(lock.bitstreamBufferPtr);
                if (!data || bytesReady == 0) {
                    snapshot.clear();
                    skipUnchanged = !(blockingSubframe && (hwStatus == 2 || hwStatus == 0));
                } else if (!blockingSubframe && hwStatus != 2 && bytesReady == collected.size() &&
                           std::memcmp(data, collected.data(), bytesReady) == 0) {
                    // Fast-path: identical cumulative prefix while hardware is still encoding next slice.
                    skipUnchanged = true;
                } else {
                    snapshot.assign(data, data + bytesReady);
                }
            } catch (...) {
                api.nvEncUnlockBitstream(session, output);
                throw;
            }
            checkNvenc(api.nvEncUnlockBitstream(session, output), "Unlock NVENC bitstream");
            if (skipUnchanged) {
                std::this_thread::yield();
                continue;
            }

            const auto scan = scanSubframes(codec, snapshot);
            if (scan.units == 0) {
                if (blockingSubframe && (hwStatus == 2 || hwStatus == 0))
                    throw std::runtime_error("NVENC returned empty subframe picture");
                std::this_thread::yield();
                continue;
            }
            if (outTs != timestamp) throw std::runtime_error("Unexpected NVENC picture timestamp");
            const auto previous = collected.size();
            // A driver can return an expanding frame prefix or only the newly available slices/tiles.
            // Ignore repeated prefixes and send each byte once, after its bitstream lock has been released.
            if (beginsWith(collected, snapshot)) {
                if (hwStatus == 2 || (blockingSubframe && hwStatus == 0)) {
                    if (emittedBytes < collected.size()) {
                        emit(std::span(collected).subspan(emittedBytes),
                            (emittedParts == 0 ? First : 0) | Last | (pictureKeyframe ? Keyframe : 0));
                        return;
                    }
                    throw std::runtime_error("NVENC ended without final subframe marker");
                }
                std::this_thread::yield();
                continue;
            }
            if (beginsWith(snapshot, collected)) {
                if (previous == 0 && !scan.startsPicture)
                    throw std::runtime_error("NVENC subframe did not begin at start of picture");
                collected.assign(snapshot.begin(), snapshot.end());
                addresses = scan.addresses;
                totalUnits = scan.units;
                pictureKeyframe |= scan.keyframe;
            } else if (previous > 0 && (codec != Codec::H264 || (!addresses.empty() && scan.addresses.front() > addresses.back()))) {
                if (snapshot.size() + previous > MaxFrameBytes) throw std::runtime_error("Oversized NVENC picture");
                collected.insert(collected.end(), snapshot.begin(), snapshot.end());
                addresses.insert(addresses.end(), scan.addresses.begin(), scan.addresses.end());
                totalUnits += scan.units;
                pictureKeyframe |= scan.keyframe;
            } else {
                throw std::runtime_error("Overlapping NVENC subframe output");
            }
            if (totalUnits > SliceCount) throw std::runtime_error("Unexpected NVENC subframe unit count");
            const bool last = (hwStatus == 2) || (blockingSubframe && hwStatus == 0) || (totalUnits == SliceCount);
            // Never exceed SliceCount wire fragments even if a driver emits extra intermediate polls.
            if (!last && emittedParts + 1 >= SliceCount) {
                if (!blockingSubframe) std::this_thread::yield();
                continue;
            }
            if (collected.size() > emittedBytes) {
                emit(std::span(collected).subspan(emittedBytes),
                    (emittedParts == 0 ? First : 0) | (last ? Last : 0) | (pictureKeyframe ? Keyframe : 0));
                emittedBytes = collected.size();
                emittedParts++;
            }
            if (last) return;
        }
        throw std::runtime_error("NVENC did not finish the picture");
    }
};

// One outstanding request. Positive values are Mbps (1..50) or kbps (500..50000),
// zero acknowledges success, and -1 tells the host to restart at the requested rate.
class RateSignal {
    HANDLE mapping = nullptr;
    LONG* slot = nullptr;
public:
    explicit RateSignal(bool enabled) {
        if (!enabled) return;
        const auto name = L"Local\\PocketFitNvencRate." + std::to_wstring(GetCurrentProcessId());
        mapping = CreateFileMappingW(INVALID_HANDLE_VALUE, nullptr, PAGE_READWRITE, 0, sizeof(LONG), name.c_str());
        if (mapping && GetLastError() != ERROR_ALREADY_EXISTS)
            slot = static_cast<LONG*>(MapViewOfFile(mapping, FILE_MAP_WRITE, 0, 0, sizeof(LONG)));
    }
    ~RateSignal() {
        if (slot) UnmapViewOfFile(slot);
        if (mapping) CloseHandle(mapping);
    }
    void apply(Encoder& encoder) {
        if (!slot) return;
        const LONG rate = InterlockedCompareExchange(slot, 0, 0);
        if (rate <= 0) return;
        try {
            int kbps;
            if (rate >= 1 && rate <= 50) kbps = static_cast<int>(rate) * 1000;
            else if (rate >= 500 && rate <= 50000) kbps = static_cast<int>(rate);
            else throw std::runtime_error("Invalid rate");
            encoder.changeRate(kbps);
            InterlockedExchange(slot, 0);
        } catch (const std::exception& e) {
            std::fprintf(stderr, "NVENC bitrate change: %s\n", e.what());
            InterlockedExchange(slot, -1);
        }
    }
};
}

#ifndef BITRATE_PROBE
int main(int argc, char** argv) {
    try {
        bool rateTest = false;
        bool eventCapture = false;
        bool hideCursor = false;
        bool vbrMode = false;
        int gopFrames = -1;
        while (argc > 7) {
            if (std::strcmp(argv[argc - 1], "--rate-test") == 0) {
                rateTest = true;
                --argc;
            } else if (std::strcmp(argv[argc - 1], "--event-capture") == 0) {
                eventCapture = true;
                --argc;
            } else if (std::strcmp(argv[argc - 1], "--hide-cursor") == 0) {
                hideCursor = true;
                --argc;
            } else if (std::strcmp(argv[argc - 1], "--vbr") == 0) {
                vbrMode = true;
                --argc;
            } else if (argc > 8 && std::strcmp(argv[argc - 2], "--gop-frames") == 0) {
                gopFrames = argument(argv[argc - 1], 1, 10000);
                argc -= 2;
            } else {
                break;
            }
        }
        if (argc < 7 || argc > 9)
            throw std::runtime_error("Expected: adapter output width height fps bitrate(Mbps|kbps) [h264|hevc|av1] [frame-limit] [--gop-frames N] [--event-capture] [--hide-cursor]");
        const int adapter = argument(argv[1], 0, 63);
        const int output = argument(argv[2], 0, 63);
        const int width = argument(argv[3], 2, 4096);
        const int height = argument(argv[4], 2, 2160);
        const int fps = argument(argv[5], 1, 120);
        const int rawBitrate = argument(argv[6], 1, 50000);
        const int bitrateKbps = rawBitrate <= 50 ? rawBitrate * 1000 : rawBitrate;
        if (bitrateKbps < 500 || bitrateKbps > 50000)
            throw std::runtime_error("Bitrate must be 1..50 Mbps or 500..50000 kbps");
        Codec codec = Codec::H264;
        uint64_t limit = UINT64_MAX;
        if (argc == 8) {
            const std::string arg7(argv[7]);
            if (arg7 == "h264" || arg7 == "hevc" || arg7 == "av1") codec = parseCodec(argv[7]);
            else limit = static_cast<uint64_t>(argument(argv[7], 1, 10000));
        } else if (argc == 9) {
            codec = parseCodec(argv[7]);
            limit = static_cast<uint64_t>(argument(argv[8], 1, 10000));
        }
        if ((width | height) & 1) throw std::runtime_error("Encoder dimensions must be even");
        if (_setmode(_fileno(stdout), _O_BINARY) < 0) throw std::runtime_error("Cannot configure video output");
        DesktopCapture capture(adapter, output, width, height, fps, !hideCursor);
        Encoder encoder;
        encoder.open(capture, width, height, fps, bitrateKbps, codec, gopFrames, vbrMode);
        std::fprintf(stderr, "NVENC %s subframe encoder ready (%dx%d, %d FPS)\n", codecLabel(codec), width, height, fps);
        const auto period = std::chrono::duration_cast<Clock::duration>(1s / static_cast<double>(fps));
        // In event-capture mode, arm AcquireNextFrame slightly before the full period elapses so
        // frame presentation wakes the encoder immediately without losing phase lock or overshooting fps.
        const auto eventMinGap = std::chrono::duration_cast<Clock::duration>(period * 85 / 100);
        CaptureClock cadence;
        KeyframeSignal keyframes;
        // Keep the normal command line compatible with helpers predating rate control.
        // Event capture is only used for fixed-rate sessions.
        RateSignal rates(!eventCapture);
        auto next = Clock::now();
        auto lastSent = next;
        auto lastKeyframe = next;
        bool haveTexture = false;
        for (uint64_t frame = 0; frame < limit;) {
            cadence.waitUntil(next);
            if (!eventCapture) next = std::max(next + period, Clock::now());
            const bool updated = capture.capture(haveTexture ? (eventCapture ? 16 : 0) : 100);
            haveTexture |= updated;
            if (!haveTexture) continue;
            const auto now = Clock::now();
            const auto captureTicks = traceFrames ? traceTicks() : 0;
            const bool forceKeyframe = keyframes.requested() || (eventCapture && now - lastKeyframe >= 1s);
            if (eventCapture && !updated && !forceKeyframe && now - lastSent < 250ms) continue;
            rates.apply(encoder);
            encoder.encode(++frame, width, height, forceKeyframe);
            if (traceFrames)
                std::fprintf(stderr, "NVENC frame: picture=%llu capture=%lld output=%lld updated=%d\n",
                    static_cast<unsigned long long>(frame), captureTicks, lastOutputTicks, int(updated));
            if (forceKeyframe) lastKeyframe = now;
            lastSent = now;
            if (eventCapture) next = now + eventMinGap;
        }
    } catch (const std::exception& error) {
        std::fprintf(stderr, "NVENC subframe: %s\n", error.what());
        return 1;
    }
}
#endif
