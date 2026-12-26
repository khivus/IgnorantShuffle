#pragma once
#include "weights.h"
#include <windows.h>
#include <wincrypt.h>
#include <fstream>
#include <algorithm>
#include <memory>
#include <set>

namespace ignorant {
// A private index. The ledger and all device journals continue using the first
// path. Physical paths are only used for playback and display.
class Relocations {
    struct Less {
        bool operator()(const std::wstring& a, const std::wstring& b) const {
            return _wcsicmp(a.c_str(), b.c_str()) < 0;
        }
    };
    std::map<std::wstring, std::string, Less> aliases_;
    std::vector<HANDLE> watches_;
    using HintFiles = std::map<std::filesystem::path, std::filesystem::file_time_type>;
    HintFiles hint_files_;
    struct Hint { std::string original, digest; double bytes; };

    // Match Android's relocationSample, including overlapping blocks for short files.
    static bool matches_sample(const std::filesystem::path& file, const Hint& hint) {
        std::ifstream in(file, std::ios::binary | std::ios::ate);
        const auto size = static_cast<long long>(in.tellg());
        if (size <= 0 || static_cast<double>(size) != hint.bytes) return false;
        std::vector<BYTE> bytes(3 * 8192);
        long long position = 0;
        DWORD used = 0;
        for (auto start : {0LL, (size - 8192) / 2, size - 8192}) {
            position = std::max(position, start);
            const auto end = std::min(size, start + 8192);
            if (end <= position) continue;
            in.seekg(position);
            if (!in.read(reinterpret_cast<char*>(bytes.data() + used), end - position)) return false;
            used += static_cast<DWORD>(end - position);
            position = end;
        }
        BYTE hash[32];
        DWORD count = sizeof(hash);
        if (!CryptHashCertificate2(L"SHA256", 0, nullptr, bytes.data(), used, hash, &count) || count != 32) return false;
        constexpr char digits[] = "0123456789abcdef";
        std::string digest;
        for (BYTE b : hash) { digest += digits[b >> 4]; digest += digits[b & 15]; }
        return digest == hint.digest;
    }

    static std::map<std::string, Hint> incoming(const HintFiles& files) {
        namespace fs = std::filesystem;
        std::map<std::string, Hint> result;
        std::map<std::string, std::set<std::string>> targets;
        for (const auto& [file, stamp] : files) {
            Weights rows;
            try {
                if (fs::file_size(file) > 8000000) continue;
                rows.load(file);
            } catch (const std::exception&) { continue; }
            for (const auto& [row, size] : rows.entries()) {
                auto split = row.find('|'), tail = row.rfind('|');
                if (split == tail || row.size() - tail != 65 || row.find_first_of("\\:") != std::string::npos) continue;
                auto absolute = [&](const std::string& relative) {
                    auto path = fs::u8path(relative);
                    if (path.empty() || path.has_root_path() || path.lexically_normal() != path ||
                        *path.begin() == L"..") return std::string{};
                    return (file.parent_path() / path).make_preferred().u8string();
                };
                auto path = absolute(row.substr(0, split));
                Hint hint{absolute(row.substr(split + 1, tail - split - 1)), row.substr(tail + 1), size};
                if (path.empty() || hint.original.empty() || path == hint.original) continue;
                targets[hint.original].insert(path);
                auto [it, added] = result.emplace(path, hint);
                if (!added && (it->second.original != hint.original || it->second.digest != hint.digest ||
                               it->second.bytes != size)) it->second.digest.clear();
            }
        }
        for (auto& [path, hint] : result)
            if (targets[hint.original].size() != 1) hint.digest.clear();
        return result;
    }
    std::vector<std::filesystem::path> indexed_roots_;
    std::map<std::string, std::vector<std::string>> inventory_;
public:
    Relocations() = default;
    Relocations(const Relocations&) = delete;
    Relocations& operator=(const Relocations&) = delete;
    ~Relocations() { close(); }
    void close() {
        for (auto watch : watches_) FindCloseChangeNotification(watch);
        watches_.clear();
    }
    bool changed() const {
        for (auto watch : watches_)
            if (WaitForSingleObject(watch, 0) == WAIT_OBJECT_0) return true;
        return false;
    }
    std::string resolve(const std::string& path) const {
        if (aliases_.empty() || path.find("://") != std::string::npos) return path;
        auto found = aliases_.find(std::filesystem::u8path(path).lexically_normal().wstring());
        return found == aliases_.end() ? path : found->second;
    }
    void scan(const std::filesystem::path& cache, const std::vector<std::filesystem::path>& roots,
              const std::string& origin = {}) {
        namespace fs = std::filesystem;
        close();
        if (roots.empty()) { aliases_.clear(); inventory_.clear(); indexed_roots_.clear(); return; }
        for (const auto& root : roots) {
            auto watch = FindFirstChangeNotificationW(root.c_str(), TRUE,
                FILE_NOTIFY_CHANGE_FILE_NAME | FILE_NOTIFY_CHANGE_DIR_NAME);
            if (watch != INVALID_HANDLE_VALUE) watches_.push_back(watch);
        }
        std::map<std::string, std::vector<std::string>> current;
        std::map<std::string, std::string> signatures;
        std::map<std::string, size_t> counts;
        static const std::set<std::wstring, Less> audio = {
            L".mp3",L".flac",L".m4a",L".aac",L".ogg",L".opus",L".wav",L".wma",L".ape",
            L".alac",L".wv",L".aiff",L".aif",L".dsf",L".dff",L".mka",L".mpc",L".tak",L".tta",L".ofr",L".ac3"
        };
        // Fetch IDs in directory batches. Opening every audio file on a
        // playback callback is particularly expensive on network drives.
        using Directory = std::unique_ptr<void, decltype(&CloseHandle)>;
        std::vector<fs::path> pending = roots;
        alignas(FILE_ID_BOTH_DIR_INFO) unsigned char buffer[32768];
        while (!pending.empty()) {
            const auto directory = std::move(pending.back());
            pending.pop_back();
            auto raw = CreateFileW(directory.c_str(), FILE_LIST_DIRECTORY,
                FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr, OPEN_EXISTING,
                FILE_FLAG_BACKUP_SEMANTICS, nullptr);
            if (raw == INVALID_HANDLE_VALUE) continue;
            Directory handle(raw, CloseHandle);
            BY_HANDLE_FILE_INFORMATION info{};
            if (!GetFileInformationByHandle(raw, &info)) continue;
            auto volume = std::to_string(info.dwVolumeSerialNumber);
            while (GetFileInformationByHandleEx(raw, FileIdBothDirectoryInfo, buffer, sizeof(buffer))) {
                DWORD offset = 0;
                for (;;) {
                    auto entry = reinterpret_cast<const FILE_ID_BOTH_DIR_INFO*>(buffer + offset);
                    std::wstring name(entry->FileName, entry->FileNameLength / sizeof(wchar_t));
                    if (!(entry->FileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) && name != L"." && name != L"..") {
                        auto path = directory / name;
                        if (entry->FileAttributes & FILE_ATTRIBUTE_DIRECTORY) pending.push_back(path);
                        else if (entry->FileId.QuadPart && audio.count(path.extension().wstring())) {
                            auto id = volume + "-" + std::to_string(entry->FileId.QuadPart) + "-"
                                + std::to_string(entry->CreationTime.QuadPart);
                            auto file = path.u8string();
                            current[id].push_back(file);
                            if (entry->EndOfFile.QuadPart > 0 && entry->LastWriteTime.QuadPart > 0) {
                                auto signature = std::to_string(entry->EndOfFile.QuadPart) + ":" +
                                    std::to_string(entry->LastWriteTime.QuadPart) + ":" + path.filename().u8string();
                                signatures[file] = signature;
                                ++counts[signature];
                            }
                        }
                    }
                    if (!entry->NextEntryOffset) break;
                    offset += entry->NextEntryOffset;
                }
            }
            if (GetLastError() != ERROR_NO_MORE_FILES)
                throw std::runtime_error("Unable to list track identities in " + directory.u8string());
        }
        // A move snapshot can arrive after the last audio file.
        HintFiles snapshots;
        for (const auto& root : roots) for (const auto& entry : fs::directory_iterator(root)) {
            const auto name = entry.path().filename().u8string();
            if (name.find("IgnorantShuffle.moves.") != 0 || entry.path().extension() != ".tsv" ||
                name == "IgnorantShuffle.moves." + origin + ".tsv" || entry.is_symlink() || !entry.is_regular_file()) continue;
            snapshots.emplace(entry.path(), entry.last_write_time());
        }
        if (roots == indexed_roots_ && inventory_ == current && snapshots == hint_files_) return;
        const auto hints = incoming(snapshots);
        Weights saved, next;
        saved.load(cache);
        // Volume + file index survives moves. Creation time guards against ID
        // reuse. Multiple hard links must never be collapsed to one identity.
        std::map<std::string, std::vector<std::string>> old, old_signatures;
        std::set<std::wstring, Less> reserved;
        std::map<std::wstring, std::pair<std::string, std::string>, Less> locations;
        std::map<std::string, std::string> last_path, saved_rows, old_ids, old_sizes;
        auto configured = [&](const fs::path& path) {
            for (const auto& root : roots) {
                auto relative = path.lexically_relative(root);
                if (!relative.empty() && *relative.begin() != L"..") return true;
            }
            return false;
        };
        for (const auto& pair : saved.entries()) {
            const auto split = pair.first.find('|');
            if (split == std::string::npos) throw std::runtime_error("Invalid track identity index");
            const auto end = pair.first.find('|', split + 1);
            if (end == std::string::npos) throw std::runtime_error("Invalid track identity row");
            auto key = pair.first.substr(split + 1, end - split - 1);
            const auto tail = pair.first.find('|', end + 1);
            if (tail == std::string::npos) throw std::runtime_error("Invalid track identity signature");
            auto physical = pair.first.substr(end + 1, tail - end - 1);
            auto signature = pair.first.substr(tail + 1);
            auto id = pair.first.substr(0, split);
            auto path = fs::u8path(key);
            if (!path.is_absolute() || path.lexically_normal() != path) throw std::runtime_error("Invalid track identity path");
            if (!configured(fs::u8path(physical)) || !configured(path)) { next.set(pair.first, 0); continue; }
            old[id].push_back(key);
            saved_rows[key] = pair.first;
            if (!signature.empty() && !current.count(id)) old_signatures[signature].push_back(key);
            locations[fs::u8path(physical).wstring()] = {id, key};
            last_path[key] = physical;
            old_ids[key] = id;
            old_sizes[key] = signature.substr(0, signature.find(':'));
            reserved.insert(path.wstring());
        }
        decltype(aliases_) aliases;
        std::set<std::string> claimed;
        std::map<fs::path, Weights> moves;
        for (const auto& [id, paths] : current) {
            const auto& previous = old[id];
            for (const auto& path : paths) {
                auto key = path;
                auto physical = fs::u8path(path).wstring();
                auto same = locations.find(physical);
                auto& signature = signatures[path];
                const auto candidates = old_signatures.find(signature);
                const auto remote = hints.find(path);
                const auto can_restore = [&] {
                    if (remote == hints.end() || paths.size() != 1 ||
                        (!previous.empty() && (previous.size() != 1 || previous.front() != path))) return false;
                    const auto& hint = remote->second;
                    const auto source = old_ids.find(hint.original);
                    return !hint.digest.empty() && source != old_ids.end() && !current.count(source->second) &&
                        old_sizes.at(hint.original) == signature.substr(0, signature.find(':')) &&
                        !fs::exists(fs::u8path(last_path.at(hint.original))) &&
                        matches_sample(fs::u8path(path), hint);
                };
                if (can_restore()) key = remote->second.original;
                else if (paths.size() == 1 && previous.size() == 1) key = previous.front();
                else if (same != locations.end() &&
                         (same->second.first == id || !current.count(same->second.first))) {
                    // A tag editor can replace the file without changing its name.
                    key = same->second.second;
                } else if (remote == hints.end() && previous.empty() && paths.size() == 1 && same == locations.end() &&
                           candidates != old_signatures.end() && candidates->second.size() == 1 &&
                           counts[signature] == 1 && !fs::exists(fs::u8path(last_path.at(candidates->second.front())))) {
                    // Cross-volume copy/delete: require a unique filename, byte
                    // size and exact last-write timestamp, and a missing source.
                    key = candidates->second.front();
                } else if (reserved.count(physical)) key += ".ignorant-" + id;
                claimed.insert(key);
                next.set(id + "|" + key + "|" + path + "|" + signature, 0);
                if (key == path) continue;
                aliases.emplace(physical, key);
                // A receiving device may see both paths before the source
                // deletion arrives. Only publish mappings within one root.
                if (origin.empty() || signature.empty() || !audio.count(fs::u8path(key).extension().wstring())) continue;
                for (const auto& root : roots) {
                    const auto from = fs::u8path(key).lexically_relative(root);
                    const auto to = fs::u8path(path).lexically_relative(root);
                    if (from.empty() || to.empty() || *from.begin() == L".." || *to.begin() == L"..") continue;
                    moves[root].set(to.generic_u8string() + "|" + from.generic_u8string(),
                                    std::stod(signature.substr(0, signature.find(':'))));
                    break;
                }
            }
        }
        for (const auto& [id, keys] : old)
            if (!current.count(id)) for (const auto& key : keys)
                if (!claimed.count(key)) next.set(saved_rows.at(key), 0);
        if (next.entries() != saved.entries()) next.save(cache);
        aliases_ = std::move(aliases);
        if (!origin.empty()) {
            if (origin.size() > 128 || origin.find_first_not_of(
                "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-") != std::string::npos)
                throw std::invalid_argument("Invalid relocation device ID");
            for (const auto& root : roots) {
                const auto file = root / ("IgnorantShuffle.moves." + origin + ".tsv");
                Weights before;
                before.load(file);
                const auto& after = moves[root];
                if (before.entries() != after.entries()) after.save(file);
            }
        }
        hint_files_ = std::move(snapshots);
        indexed_roots_ = roots;
        inventory_ = std::move(current);
    }
};
}
