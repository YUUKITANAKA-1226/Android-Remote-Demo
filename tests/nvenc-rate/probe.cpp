#define BITRATE_PROBE
#include <cstdlib>
#include "../../windows-host/nvenc-subframe/main.cpp"

struct RawInput {
    ComPtr<ID3D11Device> device;
    ComPtr<ID3D11Texture2D> texture;
    NV_ENC_BUFFER_FORMAT format = NV_ENC_BUFFER_FORMAT_ARGB;
};

int main(int argc, char** argv) try {
    if (argc < 2) throw std::runtime_error("Expected Mbps per 180 frames");
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
    RawInput input;
    ComPtr<IDXGIFactory1> factory;
    check(CreateDXGIFactory1(IID_PPV_ARGS(&factory)), "DXGI");
    ComPtr<IDXGIAdapter1> adapter;
    for (UINT i = 0; ; ++i) {
        check(factory->EnumAdapters1(i, adapter.ReleaseAndGetAddressOf()), "Find NVIDIA adapter");
        DXGI_ADAPTER_DESC1 desc{};
        check(adapter->GetDesc1(&desc), "Adapter description");
        if (desc.VendorId == 0x10de) break;
    }
    ComPtr<ID3D11DeviceContext> context;
    check(D3D11CreateDevice(adapter.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, 0, nullptr, 0,
        D3D11_SDK_VERSION, &input.device, nullptr, &context), "D3D11");
    constexpr int w = 1920, h = 1080;
    D3D11_TEXTURE2D_DESC desc{};
    desc.Width = w;
    desc.Height = h;
    desc.MipLevels = desc.ArraySize = desc.SampleDesc.Count = 1;
    desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    desc.BindFlags = D3D11_BIND_RENDER_TARGET;
    check(input.device->CreateTexture2D(&desc, nullptr, &input.texture), "Texture");
    Encoder encoder;
    encoder.open(input, w, h, 60, argument(argv[1], 1, 50), Codec::Av1);
    RateSignal rates(true);
    std::vector<uint32_t> pixels(w * h);
    CaptureClock cadence;
    auto next = Clock::now();
    for (int frame = 0; frame < (argc - 1) * 180; ++frame) {
        if (frame && frame % 180 == 0) {
            try {
                if (std::getenv("NVENC_PROBE_FAIL")) throw std::runtime_error("Injected reconfiguration failure");
                encoder.changeRate(argument(argv[1 + frame / 180], 1, 50));
            } catch (const std::exception& e) {
                std::fprintf(stderr, "%s\n", e.what());
                return 42;
            }
        }
        if (fread(pixels.data(), 4, pixels.size(), stdin) != pixels.size()) throw std::runtime_error("Short input");
        context->UpdateSubresource(input.texture.Get(), 0, nullptr, pixels.data(), w * 4, 0);
        cadence.waitUntil(next);
        next = std::max(next, Clock::now()) + 16666667ns;
        rates.apply(encoder);
        encoder.encode(frame + 1, w, h, false);
    }
} catch (const std::exception& e) {
    std::fprintf(stderr, "%s\n", e.what());
    return 1;
}
