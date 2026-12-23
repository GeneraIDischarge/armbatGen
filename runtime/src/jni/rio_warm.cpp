// Revival warm start.
//
// The emulator translates each piece of game code the first time it runs, on
// the thread that runs it. For the render thread that is a long frame whenever
// something new happens, and every launch starts from nothing. The locations it
// translated are kept in the app's files; the next launch translates them again
// in slices between its first frames, before the game needs them.
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>
#include <unordered_set>
#include <utility>
#include <vector>

#include "armbat/a32_machine.h"
#include "armbat/guest_modules.h"
#include "armbat/log.h"

namespace armbat {
namespace {

using Clock = std::chrono::steady_clock;

constexpr std::uint32_t kMagic = 0x32425752;  // "RWB2"
constexpr std::size_t kMaxBlocks = 400000;

// What the stamp below covers. Our own code sits in a segment behind it, next to variables that change while the game runs, so it can neither be hashed nor
// be trusted after an update that changed nothing else: its old addresses ended the first launch of v67 (23 Dec 01:35). It is small; it is translated as it runs.
constexpr std::uint32_t kStamped = 0xe28000;

struct Header {
    std::uint32_t magic;
    std::uint32_t base;
    std::uint32_t end;
    std::uint32_t code;  // which game code the addresses belong to
};

// The game library's code never changes after loading, but another build of it has other code at the same addresses,
// and translating the middle of something else ends the process.
std::uint32_t CodeStamp(A32Machine* machine, std::uint32_t base, std::uint32_t end) {
    const auto* data = static_cast<const unsigned char*>(machine->HostAddress(base));
    if (data == nullptr) {
        return 1;
    }
    const std::size_t length = std::min<std::size_t>(end - base, kStamped);
    std::uint64_t hash = 1469598103934665603ull;
    for (std::size_t i = 0; i + 8 <= length; i += 8) {
        std::uint64_t word;
        std::memcpy(&word, data + i, 8);
        hash = (hash ^ word) * 1099511628211ull;
        hash ^= hash >> 29;
    }
    return static_cast<std::uint32_t>(hash ^ (hash >> 32)) | 1u;
}

std::string Path() {
    char cmdline[256] = {};
    if (FILE* f = std::fopen("/proc/self/cmdline", "rb")) {
        std::fread(cmdline, 1, sizeof(cmdline) - 1, f);
        std::fclose(f);
    }
    std::string package(cmdline);
    if (const auto colon = package.find(':'); colon != std::string::npos) {
        package.resize(colon);
    }
    return "/data/data/" + package + "/files/rio_blocks";
}

GuestModule GameModule() {
    for (GuestModule& module : GuestModules()) {
        if (module.path.find("libgl2jni.so") != std::string::npos) {
            return module;
        }
    }
    return {};
}

void Append(const std::string& path, Header header, std::vector<std::uint64_t> blocks) {
    struct stat info {};
    const bool fresh = ::stat(path.c_str(), &info) != 0 || info.st_size == 0;
    if (FILE* f = std::fopen(path.c_str(), "ab")) {
        if (fresh) {
            std::fwrite(&header, sizeof(header), 1, f);
        }
        std::fwrite(blocks.data(), sizeof(std::uint64_t), blocks.size(), f);
        std::fclose(f);
    }
}

}  // namespace

// Called by the render thread after each presented frame.
void RioWarmFrame(A32Machine* machine) {
    static std::string path;
    static Header header{};
    static std::vector<std::uint64_t> pending;
    static std::unordered_set<std::uint64_t> known;
    static std::size_t next = 0;
    static std::size_t made = 0;
    static bool ready = false;
    static Clock::time_point began;
    static Clock::time_point collect;
    static std::atomic<bool> writing{false};

    if (machine == nullptr || !machine->IdleHere()) {
        return;
    }
    if (!ready) {
        const GuestModule game = GameModule();
        if (game.base == 0) {
            return;
        }
        ready = true;
        path = Path();
        header = {kMagic, game.base, game.end, CodeStamp(machine, game.base, game.end)};
        ARMBAT_LOG_INFO("RioWarm", "game code %08x", header.code);
        if (FILE* f = std::fopen(path.c_str(), "rb")) {
            Header saved{};
            if (std::fread(&saved, sizeof(saved), 1, f) == 1 && saved.magic == kMagic &&
                saved.code == header.code) {
                std::uint64_t block = 0;
                const std::uint32_t shift = game.base - saved.base;
                while (pending.size() < kMaxBlocks && std::fread(&block, sizeof(block), 1, f) == 1) {
                    const auto pc = static_cast<std::uint32_t>(block);
                    if (pc < saved.base || pc >= saved.end || pc - saved.base >= kStamped) {
                        // Another library. It can sit somewhere else in every
                        // launch, also when the game itself did not move, and
                        // the code hash does not cover it: translating what is
                        // there now aborted the process (22 Dec 00:20:36).
                        continue;
                    }
                    block = (block & 0xffffffff00000000ull) | (pc + shift);
                    if (known.insert(block).second) {
                        pending.push_back(block);
                    }
                }
                std::fclose(f);
                if (shift != 0) {
                    // Rewritten against the new addresses.
                    ::unlink(path.c_str());
                    Append(path, header, pending);
                }
            } else {
                std::fclose(f);
                ::unlink(path.c_str());
            }
        }
        // Newest first: the file is in order of first use, so its tail is what
        // happens while playing, and the start-up code at its head has run by now.
        std::reverse(pending.begin(), pending.end());
        // A launch that dies while translating must not die again next time.
        const std::string guard = path + ".busy";
        struct stat info {};
        if (::stat(guard.c_str(), &info) == 0) {
            ::unlink(guard.c_str());
            ::unlink(path.c_str());
            pending.clear();
            known.clear();
            ARMBAT_LOG_INFO("RioWarm", "the last warm start did not finish: starting over");
        } else if (!pending.empty()) {
            if (FILE* f = std::fopen(guard.c_str(), "wb")) {
                std::fclose(f);
            }
        }
        ARMBAT_LOG_INFO("RioWarm", "%zu saved blocks, game at 0x%08x", pending.size(), game.base);
        began = collect = Clock::now();
        return;
    }
    if (next < pending.size()) {
        const auto stop = Clock::now() + std::chrono::milliseconds(12);
        do {
            for (int i = 0; i < 8 && next < pending.size(); ++i) {
                made += machine->Translate(pending[next++]) ? 1 : 0;
            }
        } while (next < pending.size() && Clock::now() < stop);
        if (next >= pending.size()) {
            ARMBAT_LOG_INFO("RioWarm", "ready: %zu of %zu translated ahead in %lld ms", made,
                            pending.size(),
                            static_cast<long long>(std::chrono::duration_cast<std::chrono::milliseconds>(
                                                       Clock::now() - began)
                                                       .count()));
            pending = {};
            next = 0;
            ::unlink((path + ".busy").c_str());
            ARMBAT_LOG_INFO("RioWarm", "code cache left: %zu MB", machine->CodeSpaceLeft() >> 20);
        }
        return;
    }
    const auto now = Clock::now();
    if (now - collect < std::chrono::seconds(5) || writing.load(std::memory_order_acquire)) {
        return;
    }
    collect = now;
    std::vector<std::uint64_t> fresh;
    for (const std::uint64_t block : machine->Translated()) {
        const auto pc = static_cast<std::uint32_t>(block);
        if (pc < header.base || pc >= header.end || pc - header.base >= kStamped) {
            continue;  // only the game's own code is the same in the next launch
        }
        if (known.size() < kMaxBlocks && known.insert(block).second) {
            fresh.push_back(block);
        }
    }
    if (fresh.empty()) {
        return;
    }
    ARMBAT_LOG_INFO("RioWarm", "%zu new blocks, %zu known, %zu MB left", fresh.size(), known.size(),
                    machine->CodeSpaceLeft() >> 20);
    writing.store(true, std::memory_order_release);
    std::thread([blocks = std::move(fresh)]() mutable {
        Append(path, header, std::move(blocks));
        writing.store(false, std::memory_order_release);
    }).detach();
}

}  // namespace armbat
