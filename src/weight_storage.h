#pragma once
#include "weights.h"
#include <cstdint>

namespace ignorant {
// A sparse, single-writer journal. Timestamp zero is a local/legacy baseline.
struct TimedValue {
    std::int64_t time = 0;
    std::string origin;
    std::optional<double> value;
};
using TimedValues = std::map<std::string, TimedValue>;
TimedValues decode_timed_values(const Weights& file, const std::string& origin);
Weights encode_timed_values(const TimedValues& values);
TimedValues read_device_values(const std::filesystem::path& root, const std::string& kind);
void publish_device_values(const std::filesystem::path& root, const std::string& kind,
    const std::string& origin, const TimedValues& values);
void stamp_value(TimedValues& local, const TimedValues& observed, const std::string& key, std::optional<double> value);

struct WeightValue { double weight = default_weight; std::filesystem::path file; };

// One relative-path weights file per music root. No profile or override layers.
class WeightStorage {
    std::vector<std::filesystem::path> roots_;
    std::string filename_="IgnorantShuffle.weights.tsv";
    std::string origin_;
    std::map<std::filesystem::path, Weights> files_;
    Weights read_current(const std::filesystem::path& path) const;
    Weights& file(const std::filesystem::path& path);
public:
    void configure(const std::vector<std::filesystem::path>& roots, const std::string& filename="IgnorantShuffle.weights.tsv",
        const std::string& origin={});
    void reload();
    const auto& roots() const { return roots_; }
    bool enabled() const { return !roots_.empty(); }
    std::optional<std::filesystem::path> target(const std::string& track) const;
    WeightValue resolve(const Weights& defaults, const std::string& track);
    void set_values(const std::map<std::string,double>& values, bool only_missing=false);
    void set_many(const std::vector<std::string>& tracks, double weight);
    void clear_many(const std::vector<std::string>& tracks);
    void transfer(const std::filesystem::path& root, const std::filesystem::path& external, bool exporting);
private:
    void edit_device_weights(const std::map<std::filesystem::path, std::map<std::string,std::optional<double>>>& updates);
};

// Each installation owns one snapshot per root. A reset advances the track's
// generation, so even late-arriving contributions from the old generation expire.
class AdjustmentStorage {
public:
    struct Value {
        std::pair<int, std::string> generation;
        double combined = 0;
        double local = 0;
    };
    using Values = std::map<std::string, Value>;
    enum class Edit { SetLocal, Learn, ResetAll };
    void configure(const std::vector<std::filesystem::path>& roots, const std::string& origin);
    std::optional<Value> resolve(const std::string& track) const;
    void edit(const std::map<std::string, double>& tracks, Edit mode, double limit);
private:
    std::string origin_;
    std::map<std::filesystem::path, Values> roots_;
    std::optional<std::filesystem::path> target(const std::string& track) const;
};
}
