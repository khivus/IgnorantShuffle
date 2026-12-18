#include "weight_storage.h"
#include <algorithm>
#include <cmath>
#include <chrono>
#include <charconv>
#include <cwchar>
#include <fstream>
#include <limits>
#include <stdexcept>
#ifdef _WIN32
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif

namespace ignorant {
namespace {
bool uri(const std::string& value) { return value.find("://") != std::string::npos; }
bool same_part(const std::filesystem::path& a, const std::filesystem::path& b) {
#ifdef _WIN32
    return _wcsicmp(a.c_str(), b.c_str()) == 0;
#else
    return a == b;
#endif
}
std::optional<std::filesystem::path> within(const std::filesystem::path& path, const std::filesystem::path& folder) {
    if (folder.empty() || !path.is_absolute()) return {};
    const auto normalized = path.lexically_normal(), base = folder.lexically_normal();
    auto item = normalized.begin();
    for (const auto& part : base) {
        if (part.empty()) continue;
        if (item == normalized.end() || !same_part(*item, part)) return {};
        ++item;
    }
    std::filesystem::path relative;
    for (; item != normalized.end(); ++item) relative /= *item;
    return relative;
}
std::string key_for(const std::filesystem::path& file, const std::string& track) {
    if (!uri(track)) {
        const auto path = std::filesystem::u8path(track);
        if (path.is_relative()) return path.lexically_normal().generic_u8string();
        const auto relative = within(path, file.parent_path());
        if (relative && !relative->empty()) return relative->generic_u8string();
    }
    return track;
}

void replace_copy(const std::filesystem::path& source, const std::filesystem::path& destination) {
    if (std::filesystem::exists(destination) && std::filesystem::equivalent(source, destination)) return;
    auto temporary = destination; temporary += ".transfer-" + std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()) + ".tmp";
    try {
        std::filesystem::copy_file(source, temporary, std::filesystem::copy_options::overwrite_existing);
#ifdef _WIN32
        if (!MoveFileExW(temporary.c_str(), destination.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH))
            throw std::runtime_error("Could not replace weights file.");
#else
        std::filesystem::rename(temporary, destination);
#endif
    } catch (...) { std::error_code ignored; std::filesystem::remove(temporary, ignored); throw; }
}
}
void WeightStorage::configure(const std::vector<std::filesystem::path>& roots,const std::string& filename) {
    WeightStorage next;next.filename_=filename;
    for (const auto& root : roots) {
        if (!root.is_absolute() || !std::filesystem::is_directory(root))
            throw std::runtime_error("Choose existing absolute music-root folders.");
        const auto normalized = std::filesystem::weakly_canonical(root);
        for (const auto& other : next.roots_)
            if (within(normalized, other) || within(other, normalized))
                throw std::runtime_error("Music roots must be separate folders, without overlapping trees.");
        next.roots_.push_back(normalized);
        next.file(normalized / next.filename_);
    }
    *this = std::move(next);
}
static Weights read_weights(const std::filesystem::path& path) {
    auto backup = path; backup += ".bak";
    if (!std::filesystem::exists(path) && std::filesystem::exists(backup))
        throw std::runtime_error("Weights file is missing but its .bak exists. Restore the backup before reloading.");
    Weights weights;
    try { weights.load(path); }
    catch (const std::exception& error) { throw std::runtime_error("Cannot read " + path.u8string() + ": " + error.what()); }
    return weights;
}
Weights WeightStorage::read_current(const std::filesystem::path& path) const { return read_weights(path); }
Weights& WeightStorage::file(const std::filesystem::path& path) {
    const auto cached = files_.find(path);
    if (cached != files_.end()) return cached->second;
    return files_.emplace(path, read_current(path)).first->second;
}
std::optional<std::filesystem::path> WeightStorage::target(const std::string& track) const {
    if (uri(track)) return {};
    const auto path = std::filesystem::u8path(track);
    for (const auto& root : roots_) if (const auto relative = within(path, root); relative && !relative->empty())
        return root / filename_;
    return {};
}
WeightValue WeightStorage::resolve(const Weights& defaults, const std::string& track) {
    if (const auto path = target(track)) {
        const auto& values = file(*path).entries();
        const auto entry = values.find(key_for(*path, track));
        if (entry != values.end()) return {entry->second, *path};
    }
    return {defaults.get(track), {}};
}
void WeightStorage::set_many(const std::vector<std::string>& tracks, double weight) {
    std::map<std::string,double> values;for(const auto& track:tracks)values[track]=weight;
    set_values(values);
}
void WeightStorage::set_values(const std::map<std::string,double>& values,bool only_missing) {
    std::map<std::filesystem::path, std::map<std::string,double>> grouped;
    for (const auto& [track,weight] : values) {
        if (!std::isfinite(weight) || weight < 0) throw std::runtime_error("Weight must be finite and nonnegative.");
        const auto path = target(track);
        if (!path) throw std::runtime_error("Add this track's music root in Weight storage before saving a weight: " + track);
        grouped[*path][track]=weight;
    }
    // Validate every destination before writing any of them.
    std::map<std::filesystem::path, Weights> updates;
    for (const auto& [path, entries] : grouped) {
        auto next = read_current(path);
        const auto before=next.entries();
        for (const auto& [track,weight] : entries) {
            const auto key=key_for(path,track);
            if(!only_missing || !next.entries().count(key))next.set(key,weight);
        }
        if(next.entries()!=before)updates.emplace(path, std::move(next));
        else files_[path]=std::move(next);
    }
    std::size_t saved = 0;
    try {
        for (auto& [path, next] : updates) { next.save(path); files_[path] = std::move(next); ++saved; }
    } catch (const std::exception& error) {
        throw std::runtime_error(std::to_string(saved) + " music-root files saved before failure: " + error.what());
    }
}
void WeightStorage::clear_many(const std::vector<std::string>& tracks) {
    std::map<std::filesystem::path, std::vector<std::string>> grouped;
    for (const auto& track : tracks) {
        const auto path = target(track);
        if (!path) throw std::runtime_error("Add the music root before editing weights.");
        grouped[*path].push_back(track);
    }
    for (const auto& [path, entries] : grouped) {
        auto next = read_current(path);
        const auto before=next.entries();
        for (const auto& track : entries) next.erase(key_for(path, track));
        if(next.entries()!=before)next.save(path);
        files_[path] = std::move(next);
    }
}
void WeightStorage::transfer(const std::filesystem::path& root, const std::filesystem::path& external, bool exporting) {
    if (std::find(roots_.begin(), roots_.end(), root) == roots_.end()) throw std::runtime_error("Select a configured music root.");
    const auto canonical = root / filename_;
    if (exporting) {
        auto checked = read_current(canonical);
        if (!std::filesystem::exists(canonical)) checked.save(canonical);
        replace_copy(canonical, external);
    } else {
        Weights checked;
        if (!std::filesystem::is_regular_file(external)) throw std::runtime_error("Cannot open import file.");
        checked.load(external);
        replace_copy(external, canonical);
        files_[canonical] = std::move(checked);
    }
}

namespace {
const std::string adjustment_prefix = "IgnorantShuffle.adjustments.";
const std::string legacy_adjustments = adjustment_prefix + "tsv";

bool valid_origin(const std::string& origin) {
    return !origin.empty() && origin.size() <= 128 &&
        origin.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-") == std::string::npos;
}

std::string adjustment_filename(const std::string& origin) {
    return adjustment_prefix + origin + ".tsv";
}

using Generation = std::pair<int, std::string>;
struct Contribution { Generation generation; double delta; };
using Contributions = std::map<std::string, Contribution>;

Contributions read_contributions(const std::filesystem::path& file) {
    const auto weights = read_weights(file);
    Contributions result;
    for (const auto& [key, factor] : weights.entries()) {
        const auto first = key.find('/');
        const auto second = first == std::string::npos ? first : key.find('/', first + 1);
        if (second == std::string::npos || second + 1 == key.size() || factor > 2)
            throw std::runtime_error("Invalid adjustment row in " + file.u8string());
        int epoch = 0;
        const auto number = std::from_chars(key.data(), key.data() + first, epoch);
        const auto origin = key.substr(first + 1, second - first - 1);
        if (number.ec != std::errc{} || number.ptr != key.data() + first || epoch < 0 ||
            key.compare(0, first, std::to_string(epoch)) != 0 ||
            (epoch == 0 ? origin != "-" : !valid_origin(origin)) ||
            !result.emplace(key.substr(second + 1), Contribution{{epoch, origin}, factor - 1}).second)
            throw std::runtime_error("Invalid adjustment row in " + file.u8string());
    }
    return result;
}

struct AdjustmentFiles {
    Contributions own;
    AdjustmentStorage::Values others;

    AdjustmentStorage::Values values() const {
        auto combined = others;
        merge(combined, own, true);
        return combined;
    }

    static void merge(AdjustmentStorage::Values& values, const Contributions& rows, bool local = false) {
        for (const auto& [path, row] : rows) {
            auto& value = values[path];
            if (row.generation > value.generation) value = {row.generation};
            if (row.generation == value.generation) {
                value.combined += row.delta;
                if (local) value.local = row.delta;
            }
        }
    }
};

AdjustmentFiles read_adjustments(const std::filesystem::path& root, const std::string& origin) {
    AdjustmentFiles result;
    const auto legacy = read_weights(root / legacy_adjustments);
    for (const auto& [path, factor] : legacy.entries())
        result.others[path] = {{0, "-"}, factor - 1};
    std::vector<std::filesystem::path> peers;
    for (const auto& entry : std::filesystem::directory_iterator(root)) {
        const auto name = entry.path().filename().u8string();
        if (name.size() <= adjustment_prefix.size() + 4 || name.compare(0, adjustment_prefix.size(), adjustment_prefix) ||
            name.compare(name.size() - 4, 4, ".tsv") || !entry.is_regular_file()) continue;
        const auto peer = name.substr(adjustment_prefix.size(), name.size() - adjustment_prefix.size() - 4);
        if (peer != origin && valid_origin(peer)) peers.push_back(entry.path());
    }
    std::sort(peers.begin(), peers.end());
    for (const auto& peer : peers) AdjustmentFiles::merge(result.others, read_contributions(peer));
    result.own = read_contributions(root / adjustment_filename(origin));
    return result;
}
}

void AdjustmentStorage::configure(const std::vector<std::filesystem::path>& roots, const std::string& origin) {
    if (!valid_origin(origin)) throw std::invalid_argument("Invalid adjustment device identity");
    AdjustmentStorage next;
    next.origin_ = origin;
    for (const auto& root : roots) next.roots_.emplace(root, read_adjustments(root, origin).values());
    *this = std::move(next);
}

std::optional<std::filesystem::path> AdjustmentStorage::target(const std::string& track) const {
    if (uri(track)) return {};
    for (const auto& [root, values] : roots_) {
        if (const auto relative = within(std::filesystem::u8path(track), root); relative && !relative->empty()) return root;
    }
    return {};
}

std::optional<AdjustmentStorage::Value> AdjustmentStorage::resolve(const std::string& track) const {
    if (const auto root = target(track)) {
        const auto& values = roots_.at(*root);
        const auto entry = values.find(key_for(*root / legacy_adjustments, track));
        if (entry != values.end()) return entry->second;
    }
    return {};
}

void AdjustmentStorage::edit(const std::map<std::string, double>& tracks, Edit mode, double limit) {
    std::map<std::filesystem::path, std::map<std::string, double>> grouped;
    for (const auto& [track, input] : tracks) {
        const auto root = target(track);
        if (!root) throw std::runtime_error("Add this track's music root before saving a smart adjustment.");
        grouped[*root][key_for(*root / legacy_adjustments, track)] = input;
    }
    struct Update { Values values; std::optional<Weights> output; };
    std::map<std::filesystem::path, Update> updates;
    for (const auto& [root, edits] : grouped) {
        auto files = read_adjustments(root, origin_);
        const auto current = files.values();
        bool changed = false;
        for (const auto& [path, input] : edits) {
            const auto found = current.find(path);
            const auto value = found == current.end() ? Value{{0, "-"}} : found->second;
            auto generation = value.generation;
            double delta = input;
            if (mode == Edit::Learn) delta = std::clamp(value.local + input, -limit, limit);
            if (mode == Edit::ResetAll) {
                if (generation.first == std::numeric_limits<int>::max()) throw std::runtime_error("Smart adjustment reset limit reached.");
                generation = {generation.first + 1, origin_};
                delta = 0;
            }
            const auto prior = files.own.find(path);
            const auto factor = 1 + delta;
            if (prior != files.own.end() && prior->second.generation == generation && 1 + prior->second.delta == factor)
                continue;
            files.own[path] = {generation, factor - 1};
            changed = true;
        }
        Update update{files.values(), {}};
        if (changed) {
            update.output.emplace();
            for (const auto& [path, row] : files.own)
                update.output->set(std::to_string(row.generation.first) + "/" + row.generation.second + "/" + path, 1 + row.delta);
        }
        updates.emplace(root, std::move(update));
    }
    std::size_t saved = 0;
    try {
        for (auto& [root, update] : updates) {
            if (update.output) {
                update.output->save(root / adjustment_filename(origin_));
                ++saved;
            }
            roots_.at(root) = std::move(update.values);
        }
    } catch (const std::exception& error) {
        throw std::runtime_error(std::to_string(saved) + " music-root adjustment files saved before failure: " + error.what());
    }
}
}
