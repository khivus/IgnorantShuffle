#include "weight_storage.h"
#ifdef _WIN32
#define NOMINMAX
#include <windows.h>
#include "relocation.h"
#endif
#include "shared_settings.h"
#include <chrono>
#include <cmath>
#include <fstream>
#include <iostream>
#include <sstream>
#include <stdexcept>

namespace {
void check(bool condition, const char* message) { if (!condition) throw std::runtime_error(message); }
template<class Action> void rejects(Action action) {
    bool failed = false; try { action(); } catch (const std::exception&) { failed = true; }
    check(failed, "Expected a storage error.");
}
std::string contents(const std::filesystem::path& path) {
    std::ifstream input(path, std::ios::binary);
    return std::string(std::istreambuf_iterator<char>(input), {});
}
void write(const std::filesystem::path& path, const std::string& text) { std::ofstream(path, std::ios::binary) << text; }
}
int main() {
    namespace fs = std::filesystem;
    const auto fixture = fs::current_path() / ("storage-fixture-" + std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
    try {
        using namespace ignorant;
#ifdef _WIN32
        {
            auto music = fixture / "moves", secondRoot = fixture / "second";
            auto cache = fixture / "locations.tsv";
            fs::create_directories(music / "old");
            fs::create_directories(secondRoot);
            auto original = music / "old" / "song.flac";
            write(original, "audio");
            write(music / "old" / "other.flac", "other");
            Relocations index;
            index.scan(cache, {music, secondRoot}, "desktop");
            WeightStorage weights;
            weights.configure({music, secondRoot});
            weights.set_many({original.u8string()}, 0);
            fs::rename(music / "old", music / "new");
            auto moved = music / "new" / "song.flac";
            index.scan(cache, {music, secondRoot}, "desktop");
            check(index.resolve(moved.u8string()) == original.u8string(), "Folder rename");
            Weights hints;
            hints.load(music / "IgnorantShuffle.moves.desktop.tsv");
            check(hints.entries().at("new/song.flac|old/song.flac") == 5 && hints.entries().size() == 2,
                "Publish root-relative moves and byte sizes for incoming sync");
            auto single = secondRoot / "single.flac";
            fs::rename(moved, single);
            fs::create_directories(original.parent_path());
            fs::copy_file(single, original);
            Relocations reopened;
            reopened.scan(cache, {music, secondRoot}, "desktop");
            check(reopened.resolve(single.u8string()) == original.u8string(), "Single move after restart");
            check(weights.resolve(Weights{}, reopened.resolve(single.u8string())).weight == 0, "Exclusion survives move");
            check(reopened.resolve(original.u8string()) != original.u8string(), "Copy at old path is independent");
            Weights updated;
            updated.load(music / "IgnorantShuffle.moves.desktop.tsv");
            check(updated.entries().size() == 1 && updated.entries().count("new/other.flac|old/other.flac"),
                "No stale or cross-root move hints");
            auto source = music / "new" / "other.flac";
            auto copied = secondRoot / "other.flac";
            fs::copy_file(source, copied);
            fs::last_write_time(copied, fs::last_write_time(source));
            fs::remove(source);
            reopened.scan(cache, {music, secondRoot}, "desktop");
            check(reopened.resolve(copied.u8string()) == (music / "old" / "other.flac").u8string(),
                "Copy/delete move with a new file ID preserves the original key");
            auto one = music / "new" / "ambiguous.mp3";
            write(one, "unique");
            reopened.scan(cache, {music, secondRoot}, "desktop");
            for (auto dir : {secondRoot, music}) {
                fs::copy_file(one, dir / one.filename());
                fs::last_write_time(dir / one.filename(), fs::last_write_time(one));
            }
            fs::remove(one);
            reopened.scan(cache, {music, secondRoot}, "desktop");
            check(reopened.resolve((secondRoot / one.filename()).u8string()) != one.u8string(),
                "Two possible destinations are ambiguous");
        }
#endif
#ifdef _WIN32
        {
            auto root = fixture / "phone", cache = fixture / "phone-index.tsv";
            fs::create_directories(root / "new");
            auto source = root / "old.wav", dest = root / "new" / "renamed.wav";
            write(source, "abc");
            Relocations index;
            index.scan(cache, {root}, "desktop");
            write(dest, "abc");
            index.scan(cache, {root}, "desktop");
            check(index.resolve(dest.u8string()) == dest.u8string(), "Live copies stay separate");
            fs::remove(source);
            index.scan(cache, {root}, "desktop");
            auto hint = root / "IgnorantShuffle.moves.phone.tsv";
            write(hint, "3\tnew/renamed.wav|old.wav|" + std::string(64, '0') + "\n");
            index.scan(cache, {root}, "desktop");
            check(index.resolve(dest.u8string()) == dest.u8string(), "Ignore incorrect Android sample");
            auto time = fs::last_write_time(hint);
            write(hint, "3\tnew/renamed.wav|old.wav|ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad\n");
            fs::last_write_time(hint, time + std::chrono::seconds(2));
            index.scan(cache, {root}, "desktop");
            check(index.resolve(dest.u8string()) == source.u8string(), "Late Android move recovers original key");
            Relocations restarted;
            restarted.scan(cache, {root}, "desktop");
            check(restarted.resolve(dest.u8string()) == source.u8string(), "Android move survives restart");
        }
#endif
        Weights portable; portable.load(fs::u8path(PORTABLE_WEIGHTS_FIXTURE));
        check(portable.entries().size() == 4 && portable.get("Album/Excluded.flac") == 0 &&
            portable.get(u8"Музыка/Любимая песня.flac") == 25.125, "Windows/Android fixture preserves Unicode, zero and fractions.");
        const auto root = fixture / "Music", other = fixture / "Other library";
        fs::create_directories(root / "Artist"); fs::create_directories(other / "Artist");
        const auto first = (root / "Artist" / "Song.flac").u8string(), second = (other / "Artist" / "Song.flac").u8string();
        Weights defaults; defaults.set_default(2.5);
        WeightStorage storage; storage.configure({});
        rejects([&] { storage.set_many({first}, 9); });
        check(!fs::exists(root / "IgnorantShuffle.weights.tsv"), "No weights can be saved before root selection.");
        storage.configure({root, other});
        check(storage.resolve(defaults, first).weight == 2.5, "An unsaved track uses the configured default.");
        storage.set_many({first}, 0); storage.set_many({second}, 25.5);
        check(storage.resolve(defaults, first).weight == 0 && storage.resolve(defaults, second).weight == 25.5, "Identical relative paths in different roots have independent weights.");
        fs::create_directories(root / "Live");
        const auto live = (root / "Live" / "Song.flac").u8string();
        write(fs::u8path(first), "studio"); write(fs::u8path(live), "live");
        storage.set_many({live}, 8);
        storage.configure({root, other});
        check(storage.resolve(defaults, live).weight == 8 && storage.resolve(defaults, first).weight == 0,
            "Same filename in sibling folders survives reload with separate weights.");
        storage.clear_many({live});
        check(storage.resolve(defaults, first).weight == 0, "Clearing one version preserves the other.");
        Weights saved; saved.load(root / "IgnorantShuffle.weights.tsv");
        check(saved.entries().count("Artist/Song.flac") == 1 && saved.entries().count(first) == 0, "Only relative keys are saved in the root file.");
        check(!storage.target("https://radio/stream") && !storage.target((fixture / "outside.flac").u8string()), "URLs and unconfigured trees have no private fallback target.");
        const auto before = contents(root / "IgnorantShuffle.weights.tsv");
        const auto weights_file=root / "IgnorantShuffle.weights.tsv";
        fs::last_write_time(weights_file,fs::file_time_type::clock::now()-std::chrono::hours(1));
        const auto unchanged_time=fs::last_write_time(weights_file);
        storage.set_many({first},0);storage.clear_many({(root / "Missing.flac").u8string()});
        check(fs::last_write_time(weights_file)==unchanged_time,"Unchanged weight edits preserve modification time for sync tools.");
        rejects([&] { storage.set_many({first, (fixture / "outside.flac").u8string()}, 7); });
        check(contents(root / "IgnorantShuffle.weights.tsv") == before, "An unconfigured track rejects the whole batch before writes.");
        storage.set_many({first, second}, 7);
        check(storage.resolve(defaults, first).weight == 7 && storage.resolve(defaults, second).weight == 7, "A mixed-library batch writes each root separately.");
        saved = Weights{}; saved.load(root / "IgnorantShuffle.weights.tsv"); saved.set("Other.flac", 9); saved.save(root / "IgnorantShuffle.weights.tsv");
        storage.set_many({first}, 8);
        saved = Weights{}; saved.load(root / "IgnorantShuffle.weights.tsv");
        check(saved.get("Other.flac") == 9, "Edits preserve synchronized values that arrived after caching.");
        storage.clear_many({first});
        check(storage.resolve(defaults, first).weight == 2.5, "Use default removes the root entry.");
        using Edit = AdjustmentStorage::Edit;
        const auto offline = fixture / "Offline device";
        fs::create_directories(offline);
        const auto offline_track = (offline / "Artist" / "Song.flac").u8string();
        const auto legacy = root / "IgnorantShuffle.adjustments.tsv";
        const std::string legacy_text = "1.03\tArtist/Song.flac\n";
        write(legacy, legacy_text);
        fs::copy_file(legacy, offline / legacy.filename());
        const auto base_file = contents(weights_file);
        const auto local_shard = root / "IgnorantShuffle.adjustments.windows-first.tsv";
        const auto offline_shard = offline / "IgnorantShuffle.adjustments.android-second.tsv";
        const auto peer_shard = root / offline_shard.filename();
        AdjustmentStorage desktop, phone;
        desktop.configure({root, other}, "windows-first");
        phone.configure({offline}, "android-second");
        desktop.edit({{first, -.02}}, Edit::SetLocal, .15);
        phone.edit({{offline_track, .04}}, Edit::SetLocal, .15);
        fs::copy_file(offline_shard, peer_shard);
        fs::copy_file(local_shard, offline / local_shard.filename());
        write(root / "IgnorantShuffle.adjustments.windows-first.sync-conflict-20261218-123456-A1B2C3D.tsv", "ignored\n");
        desktop.configure({root, other}, "windows-first");
        phone.configure({offline}, "android-second");
        check(std::abs(desktop.resolve(first)->combined - .05) < 1e-12 &&
            std::abs(phone.resolve(offline_track)->combined - .05) < 1e-12 &&
            !desktop.resolve(second), "Independent offline contributions and one legacy baseline converge.");
        const auto peer_before = contents(peer_shard);
        desktop.edit({{first, 0}}, Edit::SetLocal, .15);
        check(std::abs(desktop.resolve(first)->combined - .07) < 1e-12 &&
            desktop.resolve(first)->local == 0, "Local reset removes only this device's contribution.");
        desktop.edit({{first, 0}}, Edit::ResetAll, .15);
        check(desktop.resolve(first)->combined == 0 && contents(peer_shard) == peer_before,
            "Global reset wins without editing a peer snapshot.");
        phone.edit({{offline_track, .10}}, Edit::SetLocal, .15);
        fs::copy_file(offline_shard, peer_shard, fs::copy_options::overwrite_existing);
        desktop.configure({root, other}, "windows-first");
        check(desktop.resolve(first)->combined == 0, "A stale offline edit cannot resurrect a reset.");
        fs::copy_file(local_shard, offline / local_shard.filename(), fs::copy_options::overwrite_existing);
        phone.edit({{offline_track, -.01}}, Edit::Learn, .15);
        fs::copy_file(offline_shard, peer_shard, fs::copy_options::overwrite_existing);
        desktop.configure({root, other}, "windows-first");
        check(std::abs(desktop.resolve(first)->combined + .01) < 1e-12, "New learning applies after receiving the reset.");
        desktop.edit({{first, -.15}}, Edit::SetLocal, .15);
        desktop.edit({{first, .06}}, Edit::Learn, .15);
        check(std::abs(desktop.resolve(first)->combined + .10) < 1e-12,
            "Learning updates the local contribution independently of the combined cap.");
        check(contents(legacy) == legacy_text && contents(weights_file) == base_file,
            "Adjustment edits preserve the legacy baseline file and base weights.");

        const auto synced = fixture / "Synced library";
        fs::create_directories(synced);
        const auto sync_fixture = fs::u8path(PORTABLE_WEIGHTS_FIXTURE).parent_path() / "device-sync";
        for (const auto& entry : fs::directory_iterator(sync_fixture)) fs::copy_file(entry, synced / entry.path().filename());
        const auto synced_track = (synced / "Album" / "Song.flac").u8string();
        WeightStorage synced_weights;
        synced_weights.configure({synced}, "IgnorantShuffle.weights.tsv", "windows-pc");
        auto current_rules = SharedSettings().encode();
        for (const auto& [key, record] : read_device_values(synced, "settings")) current_rules.set(key, record.value.value());
        const auto rules = SharedSettings::decode(current_rules);
        Weights synced_defaults; synced_defaults.set_default(rules.default_weight);
        AdjustmentStorage synced_adjustments;
        synced_adjustments.configure({synced}, "windows-pc");
        const auto base = synced_weights.resolve(synced_defaults, synced_track).weight;
        check(rules.cooldown == 8 && rules.minimum == 2 && base == 6 &&
            std::abs(base * (1 + synced_adjustments.resolve(synced_track)->combined) - 6.3) < 1e-12,
            "The same mixed-device fixture combines latest rules, base-weight resets and summed learning.");
        check(synced_weights.resolve(synced_defaults,(synced/"Album"/"Tie.flac").u8string()).weight == 3 &&
            synced_weights.resolve(synced_defaults,(synced/"Album"/"Excluded.flac").u8string()).weight == 0,
            "Timestamp ties are deterministic and exclusion stays distinct from a reset.");
        synced_adjustments.edit({{synced_track, 0}}, Edit::ResetAll, .15);
        synced_weights.set_many({synced_track}, 10);
        const auto published = read_device_values(synced, "weights").at("Album/Song.flac");
        check(published.value == 10 && published.time > 1700000000200 && published.origin == "windows-pc" &&
            synced_adjustments.resolve(synced_track)->combined == 0 &&
            contents(synced/"IgnorantShuffle.weights.android-phone.tsv") == contents(sync_fixture/"IgnorantShuffle.weights.android-phone.tsv"),
            "A weight edit and adjustment reset operate independently and do not rewrite the peer shard.");
        const auto imported = fixture / "import.tsv", exported = fixture / "export.tsv";
        const std::string exact = "\xef\xbb\xbf# comment\r\n2.5000\tArtist/Song.flac\r\n";
        write(imported, exact); storage.transfer(root, imported, false); storage.transfer(root, exported, true);
        check(contents(exported) == exact && contents(root / "IgnorantShuffle.weights.tsv") == exact, "Import/export copies the exact file, retaining comments, BOM, formatting and line endings.");
        saved = Weights{}; saved.load(root / "IgnorantShuffle.weights.tsv");
        check(saved.entries().size() == 1 && storage.resolve(defaults, first).weight == 2.5, "Import replaces rather than merges; export adds no playlist defaults.");
        write(imported, "9\tArtist/Song.flac\n-1\tBroken.flac\n");
        rejects([&] { storage.transfer(root, imported, false); });
        check(contents(root / "IgnorantShuffle.weights.tsv") == exact, "Invalid import cannot partially replace a root file.");
        const auto moved = fixture / "Moved library"; fs::create_directories(moved / "Artist");
        fs::copy_file(root / "IgnorantShuffle.weights.tsv", moved / "IgnorantShuffle.weights.tsv");
        WeightStorage copied; copied.configure({moved});
        check(copied.resolve(defaults, (moved / "Artist" / "Song.flac").u8string()).weight == 2.5, "Relative weights survive moving the music root.");
        rejects([&] { storage.configure({root, root / "Artist"}); });
        check(storage.roots().size() == 2, "Overlapping roots are rejected without losing the applied configuration.");
        const auto target = root / "IgnorantShuffle.weights.tsv";
        fs::create_directory(fs::path(target.wstring() + L".tmp"));
        rejects([&] { storage.set_many({first}, 10); });
        check(contents(target) == exact && storage.resolve(defaults, first).weight == 2.5, "Failed write preserves the file and effective cache.");
        fs::remove(fs::path(target.wstring() + L".tmp"));
        write(target, "invalid weights\n"); rejects([&] { storage.set_many({first}, 9); });
        rejects([&] { storage.configure({root, other}); });
        check(contents(target) == "invalid weights\n", "Corrupt weights are reported and never silently overwritten by an edit.");
        fs::rename(moved / "IgnorantShuffle.weights.tsv", moved / "IgnorantShuffle.weights.tsv.bak");
        rejects([&] { copied.configure({moved}); });
        fs::remove_all(fixture);
        std::cout << "Music-root isolation, exact transfers, relocation and transactional failures passed.\n";
        return 0;
    } catch (const std::exception& error) { std::cerr << error.what() << '\n'; return 1; }
}
