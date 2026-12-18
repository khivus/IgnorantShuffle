#pragma once
#include "weights.h"

namespace ignorant {
struct WeightValue { double weight = default_weight; std::filesystem::path file; };

// One relative-path weights file per music root. No profile or override layers.
class WeightStorage {
    std::vector<std::filesystem::path> roots_;
    std::string filename_="IgnorantShuffle.weights.tsv";
    std::map<std::filesystem::path, Weights> files_;
    Weights read_current(const std::filesystem::path& path) const;
    Weights& file(const std::filesystem::path& path);
public:
    void configure(const std::vector<std::filesystem::path>& roots, const std::string& filename="IgnorantShuffle.weights.tsv");
    const auto& roots() const { return roots_; }
    bool enabled() const { return !roots_.empty(); }
    std::optional<std::filesystem::path> target(const std::string& track) const;
    WeightValue resolve(const Weights& defaults, const std::string& track);
    void set_values(const std::map<std::string,double>& values, bool only_missing=false);
    void set_many(const std::vector<std::string>& tracks, double weight);
    void clear_many(const std::vector<std::string>& tracks);
    void transfer(const std::filesystem::path& root, const std::filesystem::path& external, bool exporting);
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
