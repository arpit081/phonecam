// DirectShow camera "PhoneCam": shows the picture that phonecam.py puts in shared memory.
// Build: python -m ziglang c++ -target x86_64-windows-gnu -O2 -s -shared -fno-exceptions -fno-rtti
//        -o phonecam.dll vcam.cpp vcam.def -lole32 -loleaut32 -lstrmiids -luuid -lwinmm
#define INITGUID
#include <windows.h>
#include <dshow.h>
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <new>
#include <vector>

// Keep in step with WindowsCamera in phonecam.py.
static const CLSID CLSID_PhoneCam = {0x6b1e4c52, 0x93d7, 0x4f0a, {0x8e, 0x21, 0x5a, 0x7c, 0x0d, 0x94, 0xb3, 0xe6}};
static const wchar_t SHARED_NAME[] = L"Local\\PhoneCam";
static const size_t SHARED_SIZE = 64 << 20, HEADER_SIZE = 4096;
struct Reader { LONG owner, tick, width, height, fps; };  // an app that shows the picture; tick proves it still does
struct Header {
    LONG width, height, slot, sequence;    // the picture; slot says which of the two is complete
    LONG offerWidth, offerHeight, offerFps;  // the most the phone can send
    LONG reserved[9];
    Reader readers[16];
};  // then, at HEADER_SIZE, two NV12 pictures

static REFERENCE_TIME frameTime(int fps) { return 10000000 / fps; }
static LONG g_objects = 0;

// ---- Picture source ----

struct Picture { const uint8_t* data; int width, height; LONG sequence; };

class SharedPicture {
    HANDLE mapping = nullptr;
    uint8_t* view = nullptr;
    Reader* reader = nullptr;
public:
    ~SharedPicture() {
        if (reader) InterlockedExchange(&reader->owner, 0);
        if (view) UnmapViewOfFile(view);
        if (mapping) CloseHandle(mapping);
    }
    // width 0 means nothing is streaming
    Picture get() {
        if (!mapping) mapping = OpenFileMappingW(FILE_MAP_READ | FILE_MAP_WRITE, FALSE, SHARED_NAME);
        if (mapping && !view) view = (uint8_t*)MapViewOfFile(mapping, FILE_MAP_READ | FILE_MAP_WRITE, 0, 0, SHARED_SIZE);
        if (!view) return {};
        const volatile Header* h = (const volatile Header*)view;
        LONG sequence = h->sequence, slot = h->slot, width = h->width, height = h->height;
        if (width < 2 || height < 2 || width > 16384 || height > 16384 || (width | height) & 1 || slot < 0 || slot > 1) return {};
        size_t size = (size_t)width * height * 3 / 2;
        if (HEADER_SIZE + 2 * size > SHARED_SIZE) return {};
        return {view + HEADER_SIZE + slot * size, (int)width, (int)height, sequence};
    }
    // Tells phonecam.py that an app is watching, and how much picture it needs. Call it all the time.
    void watch(int width, int height, int fps) {
        if (!view) return;
        LONG me = GetCurrentThreadId();
        Reader* readers = ((Header*)view)->readers;
        for (int i = 0; i < 16 && !reader; i++) {
            LONG owner = readers[i].owner;
            if (owner && GetTickCount() - (DWORD)readers[i].tick < 5000) continue;  // in use
            if (InterlockedCompareExchange(&readers[i].owner, me, owner) != owner) continue;
            readers[i].width = width;
            readers[i].height = height;
            readers[i].fps = fps;
            reader = &readers[i];
        }
        if (reader) reader->tick = GetTickCount();
    }
    Picture offer(int* fps) {
        get();
        if (!view) return {};
        const volatile Header* h = (const volatile Header*)view;
        Picture p = {nullptr, (int)h->offerWidth, (int)h->offerHeight, 0};
        *fps = h->offerFps;
        bool valid = p.width >= 16 && p.width <= 8192 && p.height >= 16 && p.height <= 8192 &&
                     !((p.width | p.height) & 1) && *fps >= 1 && *fps <= 240;
        return valid ? p : Picture{};
    }
};

// Averages every source pixel that falls into a target pixel, so shrinking keeps detail without shimmer.
static void scalePlane(const uint8_t* src, int sw, int sh, uint8_t* dst, int dstStride, int dw, int dh, int channels) {
    std::vector<uint32_t> sums(sw * channels);
    for (int y = 0; y < dh; y++) {
        int y0 = (int64_t)y * sh / dh, y1 = std::max(y0 + 1, (int)((int64_t)(y + 1) * sh / dh));
        std::fill(sums.begin(), sums.end(), 0);
        for (int sy = y0; sy < y1; sy++) {
            const uint8_t* row = src + (size_t)sy * sw * channels;
            for (int i = 0; i < sw * channels; i++) sums[i] += row[i];
        }
        uint8_t* out = dst + (size_t)y * dstStride;
        for (int x = 0; x < dw; x++) {
            int x0 = (int64_t)x * sw / dw, x1 = std::max(x0 + 1, (int)((int64_t)(x + 1) * sw / dw));
            uint32_t area = (x1 - x0) * (y1 - y0);
            for (int c = 0; c < channels; c++) {
                uint32_t sum = 0;
                for (int sx = x0; sx < x1; sx++) sum += sums[sx * channels + c];
                out[x * channels + c] = (sum + area / 2) / area;
            }
        }
    }
}

// Fits the whole picture into width x height with black bars; never crops.
static void renderNV12(const Picture& p, uint8_t* dst, int width, int height) {
    size_t lumaSize = (size_t)width * height;
    if (p.width == width && p.height == height) {
        memcpy(dst, p.data, lumaSize * 3 / 2);
        return;
    }
    memset(dst, 16, lumaSize);
    memset(dst + lumaSize, 128, lumaSize / 2);
    if (!p.width) return;
    int w = width, h = (int)((int64_t)width * p.height / p.width);
    if (h > height) { h = height; w = (int)((int64_t)height * p.width / p.height); }
    w = std::max(2, w & ~1);
    h = std::max(2, h & ~1);
    int x = (width - w) / 2 & ~1, y = (height - h) / 2 & ~1;
    scalePlane(p.data, p.width, p.height, dst + (size_t)y * width + x, width, w, h, 1);
    scalePlane(p.data + (size_t)p.width * p.height, p.width / 2, p.height / 2,
               dst + lumaSize + (size_t)y / 2 * width + x, width, w / 2, h / 2, 2);
}

static void nv12ToYUY2(const uint8_t* src, uint8_t* dst, int width, int height) {
    for (int y = 0; y < height; y++) {
        const uint8_t* luma = src + (size_t)y * width;
        const uint8_t* chroma = src + (size_t)(height + y / 2) * width;
        for (int x = 0; x < width; x += 2) {
            *dst++ = luma[x];
            *dst++ = chroma[x];
            *dst++ = luma[x + 1];
            *dst++ = chroma[x + 1];
        }
    }
}

// ---- Media types ----

struct Format { int width, height; bool yuy2; int fps; };

// The rate does not matter for a connection: the pictures are the same.
static bool operator==(const Format& a, const Format& b) {
    return a.width == b.width && a.height == b.height && a.yuy2 == b.yuy2;
}
static LONG imageSize(const Format& f) { return f.width * f.height * (f.yuy2 ? 4 : 3) / 2; }

static HRESULT fillType(AM_MEDIA_TYPE* mt, const Format& f) {
    auto* info = (VIDEOINFOHEADER*)CoTaskMemAlloc(sizeof(VIDEOINFOHEADER));
    if (!info) return E_OUTOFMEMORY;
    memset(info, 0, sizeof *info);
    info->AvgTimePerFrame = frameTime(f.fps);
    info->dwBitRate = (DWORD)std::min<int64_t>((int64_t)imageSize(f) * 8 * f.fps, MAXDWORD);
    info->bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    info->bmiHeader.biWidth = f.width;
    info->bmiHeader.biHeight = f.height;
    info->bmiHeader.biPlanes = 1;
    info->bmiHeader.biBitCount = f.yuy2 ? 16 : 12;
    info->bmiHeader.biCompression = f.yuy2 ? MAKEFOURCC('Y', 'U', 'Y', '2') : MAKEFOURCC('N', 'V', '1', '2');
    info->bmiHeader.biSizeImage = imageSize(f);
    memset(mt, 0, sizeof *mt);
    mt->majortype = MEDIATYPE_Video;
    mt->subtype = f.yuy2 ? MEDIASUBTYPE_YUY2 : MEDIASUBTYPE_NV12;
    mt->bFixedSizeSamples = TRUE;
    mt->lSampleSize = imageSize(f);
    mt->formattype = FORMAT_VideoInfo;
    mt->cbFormat = sizeof *info;
    mt->pbFormat = (BYTE*)info;
    return S_OK;
}

static HRESULT newType(AM_MEDIA_TYPE** out, const Format& f) {
    *out = (AM_MEDIA_TYPE*)CoTaskMemAlloc(sizeof(AM_MEDIA_TYPE));
    if (!*out) return E_OUTOFMEMORY;
    HRESULT hr = fillType(*out, f);
    if (FAILED(hr)) { CoTaskMemFree(*out); *out = nullptr; }
    return hr;
}

static bool parseType(const AM_MEDIA_TYPE* mt, Format* f) {
    if (!mt || mt->majortype != MEDIATYPE_Video || mt->formattype != FORMAT_VideoInfo ||
        mt->cbFormat < sizeof(VIDEOINFOHEADER) || !mt->pbFormat) return false;
    if (mt->subtype != MEDIASUBTYPE_NV12 && mt->subtype != MEDIASUBTYPE_YUY2) return false;
    const BITMAPINFOHEADER& b = ((VIDEOINFOHEADER*)mt->pbFormat)->bmiHeader;
    if (b.biWidth < 16 || b.biWidth > 8192 || b.biHeight < -8192 || b.biHeight > 8192) return false;
    REFERENCE_TIME time = ((VIDEOINFOHEADER*)mt->pbFormat)->AvgTimePerFrame;
    int fps = time > 0 ? (int)std::min<REFERENCE_TIME>(240, std::max<REFERENCE_TIME>(1, (10000000 + time / 2) / time)) : 30;
    *f = {(int)b.biWidth, (int)abs(b.biHeight), mt->subtype == MEDIASUBTYPE_YUY2, fps};
    return f->height >= 16 && !(f->width & 1) && !(f->height & 1);
}

// The phone's own size and rate first, so apps that take the default get every pixel.
static std::vector<Format> allFormats() {
    std::vector<Format> sizes = {{1920, 1440}, {1920, 1080}, {1280, 960}, {1280, 720}, {640, 480}, {640, 360}};
    std::vector<int> rates = {60, 30};
    SharedPicture shared;
    int fps = 30;
    Picture p = shared.offer(&fps);
    if (p.width) {
        Format phone = {p.width, p.height, false, fps};
        if (p.height >= 2160) sizes.insert(sizes.begin(), {3840, 2160, false, 30});
        sizes.erase(std::remove(sizes.begin(), sizes.end(), phone), sizes.end());
        sizes.insert(sizes.begin(), phone);
        rates.erase(std::remove(rates.begin(), rates.end(), fps), rates.end());
        rates.insert(rates.begin(), fps);
    }
    // Always offer 30, as many apps ask for nothing else; faster rates only if the phone has them.
    rates.erase(std::remove_if(rates.begin(), rates.end(), [fps](int rate) { return rate > std::max(fps, 30); }), rates.end());
    std::vector<Format> formats;
    for (Format f : sizes)
        for (int rate : rates)
            for (bool yuy2 : {false, true}) formats.push_back({f.width, f.height, yuy2, rate});
    return formats;
}

// ---- Enumerators ----

template <class Interface> class RefCounted : public Interface {
    LONG refs = 1;
public:
    RefCounted() { InterlockedIncrement(&g_objects); }
    virtual ~RefCounted() { InterlockedDecrement(&g_objects); }
    STDMETHODIMP_(ULONG) AddRef() override { return InterlockedIncrement(&refs); }
    STDMETHODIMP_(ULONG) Release() override {
        ULONG n = InterlockedDecrement(&refs);
        if (!n) delete this;
        return n;
    }
};

class TypeEnum : public RefCounted<IEnumMediaTypes> {
    std::vector<Format> formats;
    size_t index;
public:
    TypeEnum(std::vector<Format> f, size_t i) : formats(f), index(i) {}
    STDMETHODIMP QueryInterface(REFIID iid, void** out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (iid != IID_IUnknown && iid != IID_IEnumMediaTypes) return E_NOINTERFACE;
        AddRef();
        *out = static_cast<IEnumMediaTypes*>(this);
        return S_OK;
    }
    STDMETHODIMP Next(ULONG count, AM_MEDIA_TYPE** out, ULONG* fetched) override {
        if (!out || (count != 1 && !fetched)) return E_POINTER;
        ULONG n = 0;
        while (n < count && index < formats.size() && SUCCEEDED(newType(&out[n], formats[index]))) { n++; index++; }
        if (fetched) *fetched = n;
        return n == count ? S_OK : S_FALSE;
    }
    STDMETHODIMP Skip(ULONG count) override {
        size_t left = formats.size() - index;
        index += std::min<size_t>(count, left);
        return count <= left ? S_OK : S_FALSE;
    }
    STDMETHODIMP Reset() override { index = 0; return S_OK; }
    STDMETHODIMP Clone(IEnumMediaTypes** out) override {
        if (!out) return E_POINTER;
        *out = new (std::nothrow) TypeEnum(formats, index);
        return *out ? S_OK : E_OUTOFMEMORY;
    }
};

class PinEnum : public RefCounted<IEnumPins> {
    IPin* pin;
    bool done;
public:
    PinEnum(IPin* p, bool d) : pin(p), done(d) { pin->AddRef(); }
    ~PinEnum() { pin->Release(); }
    STDMETHODIMP QueryInterface(REFIID iid, void** out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (iid != IID_IUnknown && iid != IID_IEnumPins) return E_NOINTERFACE;
        AddRef();
        *out = static_cast<IEnumPins*>(this);
        return S_OK;
    }
    STDMETHODIMP Next(ULONG count, IPin** out, ULONG* fetched) override {
        if (!out || (count != 1 && !fetched)) return E_POINTER;
        ULONG n = 0;
        if (count && !done) { pin->AddRef(); out[0] = pin; done = true; n = 1; }
        if (fetched) *fetched = n;
        return n == count ? S_OK : S_FALSE;
    }
    STDMETHODIMP Skip(ULONG count) override {
        ULONG left = done ? 0 : 1;
        if (count) done = true;
        return count <= left ? S_OK : S_FALSE;
    }
    STDMETHODIMP Reset() override { done = false; return S_OK; }
    STDMETHODIMP Clone(IEnumPins** out) override {
        if (!out) return E_POINTER;
        *out = new (std::nothrow) PinEnum(pin, done);
        return *out ? S_OK : E_OUTOFMEMORY;
    }
};

// ---- Output pin; lives inside the filter and shares its reference count ----

class Pin : public IPin, public IAMStreamConfig, public IKsPropertySet {
    IBaseFilter* filter;
    IPin* peer = nullptr;
    IMemInputPin* input = nullptr;
    IMemAllocator* allocator = nullptr;
    Format format = {};
    bool formatSet = false;  // the app chose a format through SetFormat
    HANDLE thread = nullptr;
    volatile bool stopping = false;
    IReferenceClock* clock = nullptr;
    REFERENCE_TIME startTime = 0;

    std::vector<Format> formats() { return formatSet ? std::vector<Format>{format} : allFormats(); }

    HRESULT negotiateBuffers() {
        HRESULT hr = peer->QueryInterface(IID_IMemInputPin, (void**)&input);
        if (FAILED(hr)) return hr;
        if (FAILED(input->GetAllocator(&allocator))) {
            hr = CoCreateInstance(CLSID_MemoryAllocator, nullptr, CLSCTX_INPROC_SERVER, IID_IMemAllocator, (void**)&allocator);
            if (FAILED(hr)) return hr;
        }
        ALLOCATOR_PROPERTIES wanted = {}, actual = {};
        input->GetAllocatorRequirements(&wanted);
        wanted.cBuffers = std::max(wanted.cBuffers, 2L);
        wanted.cbBuffer = std::max(wanted.cbBuffer, imageSize(format));
        wanted.cbAlign = std::max(wanted.cbAlign, 1L);
        hr = allocator->SetProperties(&wanted, &actual);
        if (FAILED(hr)) return hr;
        if (actual.cbBuffer < imageSize(format)) return E_FAIL;
        return input->NotifyAllocator(allocator, FALSE);
    }

    HRESULT tryConnect(IPin* receiver, const Format& f) {
        AM_MEDIA_TYPE mt;
        HRESULT hr = fillType(&mt, f);
        if (FAILED(hr)) return hr;
        Format previous = format;
        format = f;
        peer = receiver;
        peer->AddRef();
        hr = receiver->ReceiveConnection(this, &mt);
        CoTaskMemFree(mt.pbFormat);
        if (SUCCEEDED(hr)) {
            hr = negotiateBuffers();
            if (FAILED(hr)) receiver->Disconnect();
        }
        if (FAILED(hr)) { release(); format = previous; }
        return hr;
    }

    void release() {
        if (input) { input->Release(); input = nullptr; }
        if (allocator) { allocator->Release(); allocator = nullptr; }
        if (peer) { peer->Release(); peer = nullptr; }
    }

    static DWORD WINAPI threadMain(void* self) { ((Pin*)self)->stream(); return 0; }

    void stream() {
        CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        timeBeginPeriod(1);
        SharedPicture shared;
        std::vector<uint8_t> nv12(format.yuy2 ? (size_t)format.width * format.height * 3 / 2 : 0);
        LONG lastSequence = 0;
        const DWORD minimumGap = 700 / format.fps;  // the phone may send faster than this app wants
        DWORD lastSent = timeGetTime() - 1000;
        bool first = true;
        while (!stopping) {
            Picture p = shared.get();
            shared.watch(format.width, format.height, format.fps);
            DWORD gap = timeGetTime() - lastSent;
            // Without a new picture, repeat at 10 fps so apps do not think the camera died.
            if (gap < 100 && (p.sequence == lastSequence || gap < minimumGap)) {
                lastSequence = p.sequence;
                Sleep(1);
                continue;
            }
            lastSequence = p.sequence;
            lastSent = timeGetTime();

            IMediaSample* sample = nullptr;
            if (FAILED(allocator->GetBuffer(&sample, nullptr, nullptr, 0))) break;  // stopping
            BYTE* data = nullptr;
            HRESULT hr = S_OK;
            if (SUCCEEDED(sample->GetPointer(&data)) && sample->GetSize() >= imageSize(format)) {
                if (format.yuy2) {
                    renderNV12(p, nv12.data(), format.width, format.height);
                    nv12ToYUY2(nv12.data(), data, format.width, format.height);
                } else {
                    renderNV12(p, data, format.width, format.height);
                }
                sample->SetActualDataLength(imageSize(format));
                sample->SetSyncPoint(TRUE);
                sample->SetDiscontinuity(first);
                first = false;
                REFERENCE_TIME now;
                if (clock && SUCCEEDED(clock->GetTime(&now))) {
                    REFERENCE_TIME begin = std::max<REFERENCE_TIME>(0, now - startTime), end = begin + frameTime(format.fps);
                    sample->SetTime(&begin, &end);
                }
                hr = input->Receive(sample);
            }
            sample->Release();
            if (hr != S_OK) break;  // the app is flushing or gone
        }
        timeEndPeriod(1);
        CoUninitialize();
    }

public:
    Pin(IBaseFilter* f) : filter(f) {}
    virtual ~Pin() { stop(); release(); }

    HRESULT pause() { return allocator ? allocator->Commit() : S_OK; }
    HRESULT run(IReferenceClock* c, REFERENCE_TIME start) {
        if (!input || thread) return S_OK;
        clock = c;
        if (clock) clock->AddRef();
        startTime = start;
        stopping = false;
        thread = CreateThread(nullptr, 0, threadMain, this, 0, nullptr);
        return thread ? S_OK : E_FAIL;
    }
    void stop() {
        stopping = true;
        if (allocator) allocator->Decommit();  // wakes GetBuffer
        if (thread) {
            WaitForSingleObject(thread, INFINITE);
            CloseHandle(thread);
            thread = nullptr;
        }
        if (clock) { clock->Release(); clock = nullptr; }
    }

    STDMETHODIMP_(ULONG) AddRef() override { return filter->AddRef(); }
    STDMETHODIMP_(ULONG) Release() override { return filter->Release(); }
    STDMETHODIMP QueryInterface(REFIID iid, void** out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (iid == IID_IUnknown || iid == IID_IPin) *out = static_cast<IPin*>(this);
        else if (iid == IID_IAMStreamConfig) *out = static_cast<IAMStreamConfig*>(this);
        else if (iid == IID_IKsPropertySet) *out = static_cast<IKsPropertySet*>(this);
        else return E_NOINTERFACE;
        AddRef();
        return S_OK;
    }

    // IPin
    STDMETHODIMP Connect(IPin* receiver, const AM_MEDIA_TYPE* mt) override {
        if (!receiver) return E_POINTER;
        if (peer) return VFW_E_ALREADY_CONNECTED;
        Format f;
        if (mt && mt->formattype != GUID{}) return parseType(mt, &f) ? tryConnect(receiver, f) : VFW_E_TYPE_NOT_ACCEPTED;
        for (const Format& candidate : formats()) {
            const GUID& subtype = candidate.yuy2 ? MEDIASUBTYPE_YUY2 : MEDIASUBTYPE_NV12;
            if (mt && mt->majortype != GUID{} && mt->majortype != MEDIATYPE_Video) break;
            if (mt && mt->subtype != GUID{} && mt->subtype != subtype) continue;
            if (SUCCEEDED(tryConnect(receiver, candidate))) return S_OK;
        }
        return VFW_E_NO_ACCEPTABLE_TYPES;
    }
    STDMETHODIMP ReceiveConnection(IPin*, const AM_MEDIA_TYPE*) override { return E_UNEXPECTED; }
    STDMETHODIMP Disconnect() override {
        if (!peer) return S_FALSE;
        if (thread) return VFW_E_NOT_STOPPED;
        release();
        return S_OK;
    }
    STDMETHODIMP ConnectedTo(IPin** out) override {
        if (!out) return E_POINTER;
        *out = peer;
        if (!peer) return VFW_E_NOT_CONNECTED;
        peer->AddRef();
        return S_OK;
    }
    STDMETHODIMP ConnectionMediaType(AM_MEDIA_TYPE* mt) override {
        if (!mt) return E_POINTER;
        if (!peer) { memset(mt, 0, sizeof *mt); return VFW_E_NOT_CONNECTED; }
        return fillType(mt, format);
    }
    STDMETHODIMP QueryPinInfo(PIN_INFO* info) override {
        if (!info) return E_POINTER;
        info->pFilter = filter;
        filter->AddRef();
        info->dir = PINDIR_OUTPUT;
        lstrcpynW(info->achName, L"Capture", 128);
        return S_OK;
    }
    STDMETHODIMP QueryDirection(PIN_DIRECTION* dir) override {
        if (!dir) return E_POINTER;
        *dir = PINDIR_OUTPUT;
        return S_OK;
    }
    STDMETHODIMP QueryId(LPWSTR* id) override {
        if (!id) return E_POINTER;
        *id = (LPWSTR)CoTaskMemAlloc(sizeof L"Capture");
        if (!*id) return E_OUTOFMEMORY;
        memcpy(*id, L"Capture", sizeof L"Capture");
        return S_OK;
    }
    STDMETHODIMP QueryAccept(const AM_MEDIA_TYPE* mt) override {
        Format f;
        return parseType(mt, &f) && (!peer || f == format) ? S_OK : S_FALSE;
    }
    STDMETHODIMP EnumMediaTypes(IEnumMediaTypes** out) override {
        if (!out) return E_POINTER;
        *out = new (std::nothrow) TypeEnum(formats(), 0);
        return *out ? S_OK : E_OUTOFMEMORY;
    }
    STDMETHODIMP QueryInternalConnections(IPin**, ULONG*) override { return E_NOTIMPL; }
    STDMETHODIMP EndOfStream() override { return E_UNEXPECTED; }
    STDMETHODIMP BeginFlush() override { return E_UNEXPECTED; }
    STDMETHODIMP EndFlush() override { return E_UNEXPECTED; }
    STDMETHODIMP NewSegment(REFERENCE_TIME, REFERENCE_TIME, double) override { return E_UNEXPECTED; }

    // IAMStreamConfig
    STDMETHODIMP SetFormat(AM_MEDIA_TYPE* mt) override {
        if (thread) return VFW_E_NOT_STOPPED;
        if (!mt) { formatSet = false; return S_OK; }
        Format f;
        if (!parseType(mt, &f)) return VFW_E_INVALIDMEDIATYPE;
        if (peer && !(f == format)) return VFW_E_ALREADY_CONNECTED;
        format = f;
        formatSet = true;
        return S_OK;
    }
    STDMETHODIMP GetFormat(AM_MEDIA_TYPE** out) override {
        if (!out) return E_POINTER;
        return newType(out, peer ? format : formats()[0]);
    }
    STDMETHODIMP GetNumberOfCapabilities(int* count, int* size) override {
        if (!count || !size) return E_POINTER;
        *count = (int)allFormats().size();
        *size = sizeof(VIDEO_STREAM_CONFIG_CAPS);
        return S_OK;
    }
    STDMETHODIMP GetStreamCaps(int index, AM_MEDIA_TYPE** out, BYTE* capsBytes) override {
        if (!out || !capsBytes) return E_POINTER;
        std::vector<Format> all = allFormats();
        if (index < 0) return E_INVALIDARG;
        if (index >= (int)all.size()) return S_FALSE;
        SIZE size = {all[index].width, all[index].height};
        auto* caps = (VIDEO_STREAM_CONFIG_CAPS*)capsBytes;
        memset(caps, 0, sizeof *caps);
        caps->guid = FORMAT_VideoInfo;
        caps->InputSize = caps->MinCroppingSize = caps->MaxCroppingSize = size;
        caps->MinOutputSize = caps->MaxOutputSize = size;
        caps->MinFrameInterval = caps->MaxFrameInterval = frameTime(all[index].fps);
        caps->MinBitsPerSecond = caps->MaxBitsPerSecond = (LONG)std::min<int64_t>((int64_t)imageSize(all[index]) * 8 * all[index].fps, MAXLONG);
        return newType(out, all[index]);
    }

    // IKsPropertySet: tells apps that this is a capture pin
    STDMETHODIMP Set(REFGUID, DWORD, void*, DWORD, void*, DWORD) override { return E_NOTIMPL; }
    STDMETHODIMP Get(REFGUID set, DWORD id, void*, DWORD, void* data, DWORD size, DWORD* returned) override {
        if (set != AMPROPSETID_Pin) return E_PROP_SET_UNSUPPORTED;
        if (id != AMPROPERTY_PIN_CATEGORY) return E_PROP_ID_UNSUPPORTED;
        if (!data && !returned) return E_POINTER;
        if (returned) *returned = sizeof(GUID);
        if (!data) return S_OK;
        if (size < sizeof(GUID)) return E_UNEXPECTED;
        memcpy(data, &PIN_CATEGORY_CAPTURE, sizeof(GUID));
        return S_OK;
    }
    STDMETHODIMP QuerySupported(REFGUID set, DWORD id, DWORD* support) override {
        if (set != AMPROPSETID_Pin) return E_PROP_SET_UNSUPPORTED;
        if (id != AMPROPERTY_PIN_CATEGORY) return E_PROP_ID_UNSUPPORTED;
        if (support) *support = KSPROPERTY_SUPPORT_GET;
        return S_OK;
    }
};

// ---- Filter ----

class Filter : public RefCounted<IBaseFilter> {
    Pin pin{this};
    FILTER_STATE state = State_Stopped;
    IFilterGraph* graph = nullptr;  // not counted: the graph owns the filter
    IReferenceClock* clock = nullptr;
    wchar_t name[128] = L"PhoneCam";
public:
    ~Filter() { pin.stop(); if (clock) clock->Release(); }
    STDMETHODIMP QueryInterface(REFIID iid, void** out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (iid != IID_IUnknown && iid != IID_IPersist && iid != IID_IMediaFilter && iid != IID_IBaseFilter) return E_NOINTERFACE;
        AddRef();
        *out = static_cast<IBaseFilter*>(this);
        return S_OK;
    }
    STDMETHODIMP GetClassID(CLSID* id) override {
        if (!id) return E_POINTER;
        *id = CLSID_PhoneCam;
        return S_OK;
    }
    STDMETHODIMP Stop() override { pin.stop(); state = State_Stopped; return S_OK; }
    STDMETHODIMP Pause() override {
        if (state == State_Running) pin.stop();
        HRESULT hr = pin.pause();
        if (SUCCEEDED(hr)) state = State_Paused;
        return hr;
    }
    STDMETHODIMP Run(REFERENCE_TIME start) override {
        if (state == State_Running) return S_OK;
        HRESULT hr = pin.pause();
        if (SUCCEEDED(hr)) hr = pin.run(clock, start);
        if (SUCCEEDED(hr)) state = State_Running;
        return hr;
    }
    STDMETHODIMP GetState(DWORD, FILTER_STATE* out) override {
        if (!out) return E_POINTER;
        *out = state;
        return state == State_Paused ? VFW_S_CANT_CUE : S_OK;  // live source: no picture while paused
    }
    STDMETHODIMP SetSyncSource(IReferenceClock* c) override {
        if (c) c->AddRef();
        if (clock) clock->Release();
        clock = c;
        return S_OK;
    }
    STDMETHODIMP GetSyncSource(IReferenceClock** out) override {
        if (!out) return E_POINTER;
        *out = clock;
        if (clock) clock->AddRef();
        return S_OK;
    }
    STDMETHODIMP EnumPins(IEnumPins** out) override {
        if (!out) return E_POINTER;
        *out = new (std::nothrow) PinEnum(&pin, false);
        return *out ? S_OK : E_OUTOFMEMORY;
    }
    STDMETHODIMP FindPin(LPCWSTR id, IPin** out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (!id || lstrcmpW(id, L"Capture")) return VFW_E_NOT_FOUND;
        pin.AddRef();
        *out = &pin;
        return S_OK;
    }
    STDMETHODIMP QueryFilterInfo(FILTER_INFO* info) override {
        if (!info) return E_POINTER;
        lstrcpynW(info->achName, name, 128);
        info->pGraph = graph;
        if (graph) graph->AddRef();
        return S_OK;
    }
    STDMETHODIMP JoinFilterGraph(IFilterGraph* g, LPCWSTR n) override {
        graph = g;
        if (n) lstrcpynW(name, n, 128);
        return S_OK;
    }
    STDMETHODIMP QueryVendorInfo(LPWSTR*) override { return E_NOTIMPL; }
};

// ---- COM entry points ----

class Factory : public RefCounted<IClassFactory> {
public:
    STDMETHODIMP QueryInterface(REFIID iid, void** out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (iid != IID_IUnknown && iid != IID_IClassFactory) return E_NOINTERFACE;
        AddRef();
        *out = static_cast<IClassFactory*>(this);
        return S_OK;
    }
    STDMETHODIMP CreateInstance(IUnknown* outer, REFIID iid, void** out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (outer) return CLASS_E_NOAGGREGATION;
        Filter* filter = new (std::nothrow) Filter;
        if (!filter) return E_OUTOFMEMORY;
        HRESULT hr = filter->QueryInterface(iid, out);
        filter->Release();
        return hr;
    }
    STDMETHODIMP LockServer(BOOL lock) override {
        lock ? InterlockedIncrement(&g_objects) : InterlockedDecrement(&g_objects);
        return S_OK;
    }
};

STDAPI DllGetClassObject(REFCLSID clsid, REFIID iid, void** out) {
    if (!out) return E_POINTER;
    *out = nullptr;
    if (clsid != CLSID_PhoneCam) return CLASS_E_CLASSNOTAVAILABLE;
    Factory* factory = new (std::nothrow) Factory;
    if (!factory) return E_OUTOFMEMORY;
    HRESULT hr = factory->QueryInterface(iid, out);
    factory->Release();
    return hr;
}

STDAPI DllCanUnloadNow() { return g_objects ? S_FALSE : S_OK; }
