// Revival: weather. Included by guest_gles.cpp, inside its anonymous namespace. GL thread only, but for the sound.
//
// The world's shaders get one array of four vectors (rioAir): the colour and density of the air, the light under the clouds, the light of the sky
// for the sea, and lamps and wetness. Clouds and rain are drawn between the world and the buttons, where the game hands over its camera
// (glPixelStorei 0x5249000b, struct look in tools/mod/mod.c). files/rio_weather: auto (or nothing), sun, clouds, cloudy, rain, storm, fog, off.
namespace rio_weather {

struct Kind { const char* name; float cover, dark, rain, fog, share; };
constexpr Kind kinds[] = {
    {"sun", 0.30f, 0.0f, 0.0f, 0.0f, 0.45f},    {"clouds", 0.52f, 0.06f, 0.0f, 0.0f, 0.25f}, {"cloudy", 0.95f, 0.45f, 0.0f, 0.10f, 0.11f},
    {"rain", 1.0f, 0.70f, 0.75f, 0.30f, 0.09f}, {"fog", 0.85f, 0.30f, 0.0f, 1.0f, 0.06f},   {"storm", 1.0f, 1.0f, 1.0f, 0.42f, 0.04f},
};
float air[16] = {1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 0, 1, 0, 0};     // colour + 1/cm, light + most, sky's light + seconds, lamps + wet + -
unsigned stamp = 1;                                                    // moves on with every picture: a program gets the numbers once in each
float now[5] = {0.30f, 0, 0, 0, 0};                                    // cover, dark, rain, fog, wet
float flash = 0, covered = 0, drift = 0;
bool off = false;
int kind = 0;
std::mt19937 dice{std::random_device{}()};
std::atomic<float> loud{0.0f};                                         // rain for the ear
std::atomic<float> thunder{0.0f};
std::atomic<long long> alive{0};

long long Millis() { return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count(); }

// Rain and thunder are made here: filtered noise, no recording. The stream ends by itself when it has been quiet for three seconds.
struct Sound {
    using Callback = int (*)(void*, void*, void*, int);
    void* lib = nullptr;
    std::atomic<bool> running{false};
    void* stream = nullptr;
    float a = 0, b = 0, c = 0, rumble = 0, rumble2 = 0, volume = 0, strike = 0;
    unsigned seed = 1;
    int quiet = 0;
    static int Fill(void*, void* user, void* data, int frames) {
        Sound& s = *static_cast<Sound*>(user);
        float* out = static_cast<float*>(data);
        const bool here = Millis() - alive.load(std::memory_order_relaxed) < 400;          // the game is paused or in the background: silence
        const float want = here ? loud.load(std::memory_order_relaxed) : 0.0f;
        s.strike = std::max(s.strike, thunder.exchange(0.0f, std::memory_order_relaxed));
        if (!here) s.strike = 0;
        for (int i = 0; i < frames; ++i) {
            s.seed = s.seed * 1664525u + 1013904223u;
            const float n = static_cast<float>(static_cast<int>(s.seed)) * (1.0f / 2147483648.0f);
            s.volume += (want - s.volume) * 0.00004f;
            s.a += (n - s.a) * 0.55f; s.b += (s.a - s.b) * 0.10f; s.c += (n - s.c) * 0.012f;      // hiss without the lowest part, and a soft roar under it
            s.rumble += (n - s.rumble) * 0.006f; s.rumble2 += (s.rumble - s.rumble2) * 0.02f;
            s.strike *= 0.999985f;
            out[i] = (s.a - s.b) * 0.16f * s.volume + s.c * 0.55f * s.volume + std::clamp(s.rumble2 * 16.0f * s.strike * (0.6f + 0.4f * std::sin(static_cast<float>(i + s.quiet) * 0.0007f)), -0.6f, 0.6f);
        }
        s.quiet = s.volume < 0.002f && s.strike < 0.01f ? s.quiet + frames : 0;
        if (s.quiet > 48000 * 3) { s.running.store(false, std::memory_order_release); return 1; }
        return 0;
    }
    template <typename T> T Get(const char* name) { return reinterpret_cast<T>(dlsym(lib, name)); }
    void Start() {
        if (running.load(std::memory_order_acquire)) return;
        if (lib == nullptr) lib = dlopen("libaaudio.so", RTLD_NOW);
        if (lib == nullptr) return;
        if (stream != nullptr) { if (auto close = Get<int (*)(void*)>("AAudioStream_close")) close(stream); stream = nullptr; }
        void* builder = nullptr;
        const auto create = Get<int (*)(void**)>("AAudio_createStreamBuilder");
        const auto format = Get<void (*)(void*, int)>("AAudioStreamBuilder_setFormat");
        const auto channels = Get<void (*)(void*, int)>("AAudioStreamBuilder_setChannelCount");
        const auto rate = Get<void (*)(void*, int)>("AAudioStreamBuilder_setSampleRate");
        const auto callback = Get<void (*)(void*, Callback, void*)>("AAudioStreamBuilder_setDataCallback");
        const auto open = Get<int (*)(void*, void**)>("AAudioStreamBuilder_openStream");
        const auto start = Get<int (*)(void*)>("AAudioStream_requestStart");
        const auto done = Get<int (*)(void*)>("AAudioStreamBuilder_delete");
        if (!create || !format || !channels || !rate || !callback || !open || !start || !done || create(&builder) != 0) return;
        format(builder, 2 /* float */); channels(builder, 1); rate(builder, 48000); callback(builder, &Sound::Fill, this);
        quiet = 0; volume = 0; strike = 0;
        if (open(builder, &stream) == 0 && stream != nullptr) { running.store(true, std::memory_order_release); if (start(stream) != 0) running.store(false); }
        done(builder);
    }
};
Sound sound;

void Choose(float seconds) {
    static float left = 0, look = 0;
    static std::string asked;
    look -= seconds;
    if (look <= 0) {
        look = 1;
        std::string name;
        if (std::FILE* f = std::fopen(RioFile("rio_weather").c_str(), "r")) {
            char word[16] = {};
            if (std::fscanf(f, "%15s", word) == 1) name = word;
            std::fclose(f);
        }
        if (name == "auto") name.clear();
        if (name != asked) { asked = name; left = 0; }
        off = asked == "off";
    }
    left -= seconds;
    if (left > 0) return;
    left = 1;
    if (!asked.empty()) {
        for (int i = 0; i < 6; ++i) if (asked == kinds[i].name && kind != i) { kind = i; ARMBAT_LOG_INFO("RioWeather", "%s, asked for", kinds[i].name); }
        return;
    }
    static bool first = true;
    const int before = kind;
    float at = std::uniform_real_distribution<float>(0, 1)(dice);
    for (kind = 0; kind < 5 && (at -= kinds[kind].share) > 0;) ++kind;
    if (first) kind = 0;                                                                  // a game begins in the sun
    first = false;
    if (before == kind && kind > 1) kind = 1;                                             // bad weather never twice in a row
    left = std::uniform_real_distribution<float>(kind > 1 ? 150.0f : 260.0f, kind > 1 ? 330.0f : 600.0f)(dice);
    ARMBAT_LOG_INFO("RioWeather", "%s for %.0f s", kinds[kind].name, static_cast<double>(left));
}

// Once a picture. sky = the light on the sky at this hour, 1 = noon (tools/sky).
void Step(const float* sky, float lamps, bool roof, bool room) {
    static long long last = Millis();
    const long long t = Millis();
    const float dt = std::min(static_cast<float>(t - last) * 0.001f, 0.1f);
    last = t;
    alive.store(t, std::memory_order_relaxed);
    Choose(dt);
    const Kind& k = kinds[kind];
    const float want[4] = {off ? 0 : k.cover, off ? 0 : k.dark, off ? 0 : k.rain, off ? 0 : k.fog};
    for (int i = 0; i < 4; ++i) {
        const float d = want[i] - now[i], most = dt * (off ? 2.0f : 1.0f / 30.0f);        // half a minute from one kind to another
        now[i] += std::clamp(d, -most, most);
    }
    now[4] += std::clamp((now[2] > 0.15f ? 1.0f : 0.0f) - now[4], -dt / 90.0f, dt / 25.0f);  // the streets dry slowly
    covered += std::clamp((roof ? 1.0f : 0.0f) - covered, -dt * 3, dt * 3);
    drift = std::fmod(drift + dt * (0.6f + now[1]), 40000.0f);
    if (kind == 5 && now[1] > 0.8f && !off) {
        static float next = 5;
        if ((next -= dt) <= 0) { next = std::uniform_real_distribution<float>(7, 24)(dice); flash = 1; thunder.store(room ? 0.4f : 1.0f, std::memory_order_relaxed); }
    }
    flash = flash > 0.01f ? flash * std::exp(-dt * (flash > 0.6f ? 9.0f : 4.0f)) : 0;
    loud.store(now[2] * (roof || room ? 0.35f : 1.0f), std::memory_order_relaxed);
    if (now[2] > 0.02f || flash > 0.5f) sound.Start();

    const float grey = std::min(1.0f, now[1] * 1.6f + now[3]), low = 1.0f - 0.38f * now[1];
    const float clear[3] = {0.66f, 0.80f, 0.93f}, dull[3] = {0.73f, 0.755f, 0.78f};
    for (int i = 0; i < 3; ++i) air[i] = sky[i] * (clear[i] + (dull[i] - clear[i]) * grey) * low + flash * 0.35f;
    air[3] = std::exp(std::log(1.0f / 46000.0f) + (std::log(1.0f / 6500.0f) - std::log(1.0f / 46000.0f)) * now[3]);
    air[7] = off || room ? 0.0f : 0.20f + 0.77f * std::min(1.0f, now[3] * 1.4f + 0.25f * now[1]);
    const float under[3] = {0.66f, 0.70f, 0.77f};
    for (int i = 0; i < 3; ++i) air[4 + i] = room ? 1.0f : 1.0f + (under[i] - 1.0f) * now[1] + flash * 0.5f;
    for (int i = 0; i < 3; ++i) air[8 + i] = sky[i] * air[4 + i];
    air[12] = lamps;
    air[13] = 1.0f - 0.26f * now[4] * (room ? 0.0f : 1.0f);
    ++stamp;
}

unsigned Shader(unsigned kind_of, const char* text) {
    static const auto create = Gl<unsigned (*)(unsigned)>("glCreateShader");
    static const auto source = Gl<void (*)(unsigned, int, const char* const*, const int*)>("glShaderSource");
    static const auto compile = Gl<void (*)(unsigned)>("glCompileShader");
    const unsigned h = create(kind_of);
    source(h, 1, &text, nullptr);
    compile(h);
    return h;
}
unsigned Program(const char* vs, const char* fs, const char* what) {
    static const auto program = Gl<unsigned (*)()>("glCreateProgram");
    static const auto attach = Gl<void (*)(unsigned, unsigned)>("glAttachShader");
    static const auto bind_name = Gl<void (*)(unsigned, unsigned, const char*)>("glBindAttribLocation");
    static const auto link = Gl<void (*)(unsigned)>("glLinkProgram");
    static const auto linked = Gl<void (*)(unsigned, unsigned, int*)>("glGetProgramiv");
    const unsigned p = program();
    attach(p, Shader(0x8B31, vs));
    attach(p, Shader(0x8B30, fs));
    bind_name(p, 0, "p");
    link(p);
    int ok = 0;
    linked(p, 0x8B82, &ok);
    ARMBAT_LOG_INFO("RioWeather", "%s shader %s", what, ok ? "ready" : "FAILED");
    return ok ? p : 0;
}

constexpr const char* kCloudVs = R"(attribute vec4 p; uniform mat4 V, P; uniform float far; varying highp vec3 dir;
void main(){ vec3 e = vec3(p.x / P[0][0], p.y / P[1][1], P[2][3]); dir = e * mat3(V[0].xyz, V[1].xyz, V[2].xyz); gl_Position = vec4(p.xy, far, 1.0); })";
constexpr const char* kCloudFs = R"(precision highp float; uniform sampler2D noise; uniform vec4 a, b, c; varying highp vec3 dir;
void main(){
  vec3 d = normalize(dir);
  float up = d.z; if (up < 0.004) discard;
  vec2 u = d.xy / (up + 0.10) * 0.11 + c.xy;
  float n = texture2D(noise, u + vec2(a.w, a.w * 0.4)).r * 0.60 + texture2D(noise, u * 2.7 + vec2(a.w * 1.9, -a.w * 0.6)).g * 0.27 + texture2D(noise, u * 7.1 - vec2(a.w * 2.6, a.w)).b * 0.13;
  float shade = texture2D(noise, u + vec2(a.w + 0.012, a.w * 0.4 + 0.012)).r;
  float edge = 1.0 - b.w; float k = smoothstep(edge, edge + 0.30 - 0.12 * b.w, n);
  float full = smoothstep(0.75, 1.0, b.w); k = max(k, full * (0.80 + 0.2 * n));
  k *= mix(smoothstep(0.02, 0.22, up), 1.0, full);
  vec3 col = b.rgb * (0.80 + 0.42 * (n - shade) * 2.0 + 0.24 * (1.0 - k)) * mix(1.0, 0.70 + 0.55 * n, full);
  col = mix(col, a.rgb, full * smoothstep(0.30, 0.0, up));
  gl_FragColor = vec4(col, 1.0) * clamp(k, 0.0, 1.0) * c.z;
})";
constexpr const char* kRainVs = R"(attribute vec4 p; uniform mat4 V, P; uniform vec4 cam; uniform vec4 fall; varying float k;
void main(){
  vec3 box = vec3(1500.0, 1500.0, 1100.0);
  vec3 v = vec3(fall.xy, -1.0);
  vec3 q = (fract(p.xyz - cam.xyz / box + v * fall.z * (0.85 + 0.3 * p.x) / box) - 0.5) * box;
  float side = mod(p.w, 2.0) * 2.0 - 1.0, top = floor(p.w * 0.5);
  float d = length(q);
  vec3 across = normalize(cross(v, q));
  vec3 w = cam.xyz + q - v * (top * 62.0) + across * side * (0.28 + d * 0.0011);
  k = (1.0 - top) * smoothstep(60.0, 200.0, d) * (1.0 - smoothstep(450.0, 740.0, d));
  gl_Position = P * (V * vec4(w, 1.0));
})";
constexpr const char* kRainFs = R"(precision mediump float; uniform vec4 col; varying float k; void main(){ gl_FragColor = vec4(col.rgb, 1.0) * (k * col.a); })";

// Everything that the engine has set and we touch is put back, as in RioField.
void Draw(const float* cam, const float* view, const float* proj) {
    static const auto get = Gl<void (*)(unsigned, int*)>("glGetIntegerv");
    static const auto is = Gl<unsigned char (*)(unsigned)>("glIsEnabled");
    static const auto enable = Gl<void (*)(unsigned)>("glEnable");
    static const auto disable = Gl<void (*)(unsigned)>("glDisable");
    static const auto use = Gl<void (*)(unsigned)>("glUseProgram");
    static const auto place = Gl<int (*)(unsigned, const char*)>("glGetUniformLocation");
    static const auto matrix = Gl<void (*)(int, int, unsigned char, const float*)>("glUniformMatrix4fv");
    static const auto vec4 = Gl<void (*)(int, float, float, float, float)>("glUniform4f");
    static const auto one = Gl<void (*)(int, float)>("glUniform1f");
    static const auto whole = Gl<void (*)(int, int)>("glUniform1i");
    static const auto bind = Gl<void (*)(unsigned, unsigned)>("glBindBuffer");
    static const auto on_attr = Gl<void (*)(unsigned)>("glEnableVertexAttribArray");
    static const auto off_attr = Gl<void (*)(unsigned)>("glDisableVertexAttribArray");
    static const auto attr = Gl<void (*)(unsigned, int, unsigned, unsigned char, int, const void*)>("glVertexAttribPointer");
    static const auto attr_is = Gl<void (*)(unsigned, unsigned, int*)>("glGetVertexAttribiv");
    static const auto attr_at = Gl<void (*)(unsigned, unsigned, void**)>("glGetVertexAttribPointerv");
    static const auto blend = Gl<void (*)(unsigned, unsigned, unsigned, unsigned)>("glBlendFuncSeparate");
    static const auto draw = Gl<void (*)(unsigned, int, int)>("glDrawArrays");
    static const auto depth_write = Gl<void (*)(unsigned char)>("glDepthMask");
    static const auto depth_how = Gl<void (*)(unsigned)>("glDepthFunc");
    static const auto unit = Gl<void (*)(unsigned)>("glActiveTexture");
    static const auto texture = Gl<void (*)(unsigned, unsigned)>("glBindTexture");
    static const auto textures = Gl<void (*)(int, unsigned*)>("glGenTextures");
    static const auto image = Gl<void (*)(unsigned, int, int, int, int, int, unsigned, unsigned, const void*)>("glTexImage2D");
    static const auto param = Gl<void (*)(unsigned, unsigned, int)>("glTexParameteri");
    static const auto mips = Gl<void (*)(unsigned)>("glGenerateMipmap");
    static const auto buffers = Gl<void (*)(int, unsigned*)>("glGenBuffers");
    static const auto fill = Gl<void (*)(unsigned, long, const void*, unsigned)>("glBufferData");
    static const auto align = Gl<void (*)(unsigned, int)>("glPixelStorei");
    if (get == nullptr || attr_is == nullptr || blend == nullptr || draw == nullptr || mips == nullptr || fill == nullptr) return;
    static bool bad = false;
    if (bad || off) return;
    static unsigned clouds = 0, drops = 0, noise = 0, quad = 0;
    static int cu[8], ru[6];
    constexpr int kDrops = 1100;
    int was_program = 0, array = 0, was_unit = 0, was_texture = 0;
    get(0x8B8D, &was_program); get(0x8894, &array); get(0x84E0, &was_unit);
    unit(0x84C7);
    get(0x8069, &was_texture);
    if (clouds == 0) {
        clouds = Program(kCloudVs, kCloudFs, "cloud");
        drops = Program(kRainVs, kRainFs, "rain");
        if (clouds == 0 || drops == 0) { bad = true; unit(static_cast<unsigned>(was_unit)); return; }
        const char* cn[] = {"V", "P", "far", "a", "b", "c", "noise"};
        for (int i = 0; i < 7; ++i) cu[i] = place(clouds, cn[i]);
        const char* rn[] = {"V", "P", "cam", "fall", "col"};
        for (int i = 0; i < 5; ++i) ru[i] = place(drops, rn[i]);
        // Noise that repeats: three layers of it in one picture of 256
        std::vector<unsigned char> px(256 * 256 * 4);
        std::mt19937 r{7};
        for (int ch = 0; ch < 4; ++ch) {
            std::vector<float> sum(256 * 256, 0.0f);
            float w = 0.5f, all = 0;
            for (int cells = ch == 0 ? 6 : 10; cells <= 160; cells *= 2, w *= 0.52f) {
                std::vector<float> g(static_cast<std::size_t>(cells * cells));
                for (float& v : g) v = std::uniform_real_distribution<float>(0, 1)(r);
                all += w;
                for (int y = 0; y < 256; ++y) for (int x = 0; x < 256; ++x) {
                    const float fx = static_cast<float>(x * cells) / 256.0f, fy = static_cast<float>(y * cells) / 256.0f;
                    const int ix = static_cast<int>(fx), iy = static_cast<int>(fy);
                    float tx = fx - static_cast<float>(ix), ty = fy - static_cast<float>(iy);
                    tx = tx * tx * (3 - 2 * tx); ty = ty * ty * (3 - 2 * ty);
                    const auto at = [&](int a, int b) { return g[static_cast<std::size_t>((b % cells) * cells + a % cells)]; };
                    const float lo = at(ix, iy) + (at(ix + 1, iy) - at(ix, iy)) * tx, hi = at(ix, iy + 1) + (at(ix + 1, iy + 1) - at(ix, iy + 1)) * tx;
                    sum[static_cast<std::size_t>(y * 256 + x)] += w * (lo + (hi - lo) * ty);
                }
            }
            float lowest = 9, highest = 0;
            for (float& v : sum) { v /= all; lowest = std::min(lowest, v); highest = std::max(highest, v); }
            for (std::size_t i = 0; i < sum.size(); ++i) px[i * 4 + static_cast<std::size_t>(ch)] = static_cast<unsigned char>(255.0f * (sum[i] - lowest) / (highest - lowest));
        }
        int was_align = 4;
        get(0x0CF5, &was_align);
        textures(1, &noise);
        texture(0x0DE1, noise);
        align(0x0CF5, 4);
        image(0x0DE1, 0, 0x1908, 256, 256, 0, 0x1908, 0x1401, px.data());
        mips(0x0DE1);
        param(0x0DE1, 0x2801, 0x2703); param(0x0DE1, 0x2800, 0x2601); param(0x0DE1, 0x2802, 0x2901); param(0x0DE1, 0x2803, 0x2901);
        align(0x0CF5, was_align);
        std::vector<float> v = {-1, -1, 0, 0, 3, -1, 0, 0, -1, 3, 0, 0};
        for (int i = 0; i < kDrops; ++i) {
            float q[3];
            for (float& x : q) x = std::uniform_real_distribution<float>(0, 1)(r);
            for (const float corner : {0.0f, 1.0f, 2.0f, 2.0f, 1.0f, 3.0f}) v.insert(v.end(), {q[0], q[1], q[2], corner});
        }
        buffers(1, &quad);
        bind(0x8892, quad);
        fill(0x8892, static_cast<long>(v.size() * sizeof(float)), v.data(), 0x88E4);
    }
    int src_rgb = 0, dst_rgb = 0, src_a = 0, dst_a = 0, mask = 0, how = 0, a_on = 0, a_size = 0, a_type = 0, a_norm = 0, a_stride = 0, a_buffer = 0;
    void* a_ptr = nullptr;
    get(0x80C9, &src_rgb); get(0x80C8, &dst_rgb); get(0x80CB, &src_a); get(0x80CA, &dst_a); get(0x0B72, &mask); get(0x0B74, &how);
    attr_is(0, 0x8622, &a_on); attr_is(0, 0x8623, &a_size); attr_is(0, 0x8625, &a_type); attr_is(0, 0x886A, &a_norm); attr_is(0, 0x8624, &a_stride); attr_is(0, 0x889F, &a_buffer);
    attr_at(0, 0x8645, &a_ptr);
    const bool b_on = is(0x0BE2) != 0, d_on = is(0x0B71) != 0, c_on = is(0x0B44) != 0, s_on = is(0x0C11) != 0, st_on = is(0x0B90) != 0;
    enable(0x0BE2); enable(0x0B71); disable(0x0B44); disable(0x0C11); disable(0x0B90);
    depth_write(0);
    depth_how(0x0203 /* LEQUAL */);
    blend(1, 0x0303, 0, 1);
    bind(0x8892, quad);
    on_attr(0);
    attr(0, 4, 0x1406, 0, 16, nullptr);
    texture(0x0DE1, noise);
    if (now[0] > 0.01f) {
        static float depth = 0.99995f;
        static int seen = 0;
        if (seen++ % 120 == 0) if (std::FILE* f = std::fopen(RioFile("rio_cloud").c_str(), "r")) { float v = 0; if (std::fscanf(f, "%f", &v) == 1) depth = v; std::fclose(f); }
        use(clouds);
        matrix(cu[0], 1, 0, view); matrix(cu[1], 1, 0, proj);
        one(cu[2], depth);
        vec4(cu[3], air[0], air[1], air[2], drift * 0.00075f);
        const float day = 1.06f - 0.52f * now[1];
        vec4(cu[4], air[8] / air[4] * day + flash * 0.6f, air[9] / air[5] * day + flash * 0.6f, air[10] / air[6] * day + flash * 0.7f, now[0]);
        vec4(cu[5], cam[0] * 1.2e-6f, cam[1] * 1.2e-6f, 1.0f, 0);
        whole(cu[6], 7);
        draw(4, 0, 3);
    }
    const float rain = now[2] * (1.0f - covered);
    if (rain > 0.02f) {
        use(drops);
        matrix(ru[0], 1, 0, view); matrix(ru[1], 1, 0, proj);
        vec4(ru[2], cam[0], cam[1], cam[2], 0);
        static float fallen = 0;
        static long long last = Millis();
        const long long t = Millis();
        fallen = std::fmod(fallen + std::min(static_cast<float>(t - last), 100.0f) * 1.25f, 660000.0f);      // 12.5 m a second
        last = t;
        vec4(ru[3], 0.10f + 0.12f * now[1], 0.05f, fallen, 0);
        vec4(ru[4], 0.25f + 0.6f * air[0], 0.27f + 0.6f * air[1], 0.30f + 0.6f * air[2], 0.42f * std::min(1.0f, rain * 1.3f));
        draw(4, 3, static_cast<int>(static_cast<float>(kDrops) * std::min(1.0f, rain)) * 6);
    }
    texture(0x0DE1, static_cast<unsigned>(was_texture));
    unit(static_cast<unsigned>(was_unit));
    bind(0x8892, static_cast<unsigned>(a_buffer));
    if (a_size >= 1 && a_size <= 4 && a_type != 0) attr(0, a_size, static_cast<unsigned>(a_type), static_cast<unsigned char>(a_norm), a_stride, a_ptr);
    if (a_on == 0) off_attr(0);
    bind(0x8892, static_cast<unsigned>(array));
    use(static_cast<unsigned>(was_program));
    blend(static_cast<unsigned>(src_rgb), static_cast<unsigned>(dst_rgb), static_cast<unsigned>(src_a), static_cast<unsigned>(dst_a));
    depth_write(static_cast<unsigned char>(mask != 0));
    depth_how(static_cast<unsigned>(how));
    if (!b_on) disable(0x0BE2);
    if (!d_on) disable(0x0B71);
    if (c_on) enable(0x0B44);
    if (s_on) enable(0x0C11);
    if (st_on) enable(0x0B90);
}

}  // namespace rio_weather
