#include "shared_settings.h"
#include "settings_window.h"
#include <windows.h>
#include <commdlg.h>
#include <commctrl.h>
#include <shellapi.h>
#include <shobjidl.h>
#include <apiPlugin.h>
#include <apiPlayer.h>
#include <apiMessages.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <deque>
#include <ctime>
#include <fstream>
#include <iomanip>
#include <iterator>
#include <limits>
#include <locale>
#include <memory>
#include <mutex>
#include <set>
#include <sstream>
#include <stdexcept>
#include <utility>
#include "weights.h"
#include "windows_statistics.h"
#include "statistics_files.h"
#include "statistics_window.h"
#include "weight_storage.h"
#include "track_table.h"
#include "resource.h"
#include "monitor.h"
#include "logging.h"
#include "build_config.h"
#include "update_client.h"
#include "update_install.h"

namespace {
HINSTANCE module;
template<class T> class Ref {
    T* value_ = nullptr;
public:
    Ref() = default;
    Ref(const Ref& other) : value_(other.value_) { if (value_) value_->AddRef(); }
    Ref(Ref&& other) noexcept : value_(std::exchange(other.value_, nullptr)) {}
    ~Ref() { if (value_) value_->Release(); }
    Ref& operator=(Ref other) noexcept { std::swap(value_, other.value_); return *this; }
    T* get() const { return value_; }
    T* operator->() const { return value_; }
    explicit operator bool() const { return value_ != nullptr; }
    T** put() { if (value_) value_->Release(); value_ = nullptr; return &value_; }
    void** out() { return reinterpret_cast<void**>(put()); }
};
template<class T> Ref<T> query(IUnknown* source, REFIID iid) {
    Ref<T> result;
    if (source) source->QueryInterface(iid, result.out());
    return result;
}
Ref<IAIMPString> string_property(IAIMPPropertyList* source, int property) {
    Ref<IAIMPString> value;
    if (source) source->GetValueAsObject(property, IID_IAIMPString, value.out());
    return value;
}
std::wstring wide(IAIMPString* value) {
    return value ? std::wstring(value->GetData(), value->GetLength()) : std::wstring();
}
std::string utf8(const std::wstring& text) {
    if (text.empty()) return {};
    const auto length = WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, text.data(), static_cast<int>(text.size()), nullptr, 0, nullptr, nullptr);
    if (!length) throw std::runtime_error("Invalid track filename.");
    std::string result(length, '\0');
    WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, text.data(), static_cast<int>(text.size()), result.data(), length, nullptr, nullptr);
    return result;
}
std::wstring from_utf8(const std::string& text) {
    if (text.empty()) return {};
    const auto length = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text.data(), static_cast<int>(text.size()), nullptr, 0);
    if (!length) throw std::runtime_error("Invalid UTF-8 in weights file.");
    std::wstring result(length, L'\0');
    MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text.data(), static_cast<int>(text.size()), result.data(), length);
    return result;
}
Ref<IAIMPFileInfo> item_info(IAIMPPlaylistItem* item) {
    Ref<IAIMPFileInfo> info;
    if (item) item->GetValueAsObject(AIMP_PLAYLISTITEM_PROPID_FILEINFO, IID_IAIMPFileInfo, info.out());
    return info;
}
std::string track_key(IAIMPPlaylistItem* item) {
    auto name = wide(string_property(item, AIMP_PLAYLISTITEM_PROPID_FILENAME).get());
    if (name.find(L"://") == std::wstring::npos && !std::filesystem::path(name).is_absolute()) {
        const auto info = item_info(item);
        const auto full = wide(string_property(info.get(), AIMP_FILEINFO_PROPID_FILENAME).get());
        if (std::filesystem::path(full).is_absolute()) name = full;
    }
    return utf8(name);
}
bool same_object(IUnknown* first, IUnknown* second) {
    const auto a = query<IUnknown>(first, IID_IUnknown);
    const auto b = query<IUnknown>(second, IID_IUnknown);
    return a && b && a.get() == b.get();
}

// The custom queue value identifies a playback occurrence, not just a filename.
// A repeat of the same track is a fresh occurrence with its own weighted draw.
const GUID iid_queue_token = {0x62aa2619, 0x77ae, 0x4570, {0xb4, 0xae, 0x1e, 0x06, 0x91, 0x9c, 0xaa, 0x01}};
struct FinitePass {
    unsigned long long generation = 0;
    Ref<IAIMPPlaylist> playlist;
    std::set<std::string> played;
};
struct Occurrence {
    unsigned long long id = 0;
    Ref<IAIMPPlaylistItem> item;
    Ref<IAIMPPlaylist> playlist;
    std::weak_ptr<Occurrence> previous;
    std::weak_ptr<Occurrence> next;
    ignorant::Selection decision;
    ignorant::Selection incoming_decision;
    ignorant::CooldownPool cooldown;
    bool decision_ready = false;
    bool started = false;
    bool planned = false;
    bool roll_counted = false;
    bool rerolled = false;
    bool incoming_fallback = false;
    std::shared_ptr<FinitePass> pass;
    std::shared_ptr<std::vector<std::string>> pass_path;
    std::size_t pass_position = 0;
    ignorant::FinitePool finite_pool;
    bool pass_end = false;
    int end_action = -1;
};
class QueueToken final : public IUnknown {
    std::atomic<ULONG> references_{1};
public:
    std::shared_ptr<Occurrence> value;
    bool history_navigation;
    explicit QueueToken(std::shared_ptr<Occurrence> occurrence, bool history = false)
        : value(std::move(occurrence)), history_navigation(history) {}
    HRESULT WINAPI QueryInterface(REFIID iid, void** output) override {
        if (!output) return E_POINTER;
        *output = nullptr;
        if (iid != IID_IUnknown && iid != iid_queue_token) return E_NOINTERFACE;
        *output = static_cast<IUnknown*>(this);
        AddRef();
        return S_OK;
    }
    ULONG WINAPI AddRef() override { return ++references_; }
    ULONG WINAPI Release() override { const auto count = --references_; if (!count) delete this; return count; }
};
std::shared_ptr<Occurrence> occurrence_from(IUnknown* current, bool* history_navigation = nullptr) {
    if (history_navigation) *history_navigation = false;
    auto token = query<IUnknown>(current, iid_queue_token);
    if (!token) {
        auto entry = query<IAIMPPlaybackQueueItem>(current, IID_IAIMPPlaybackQueueItem);
        if (entry) {
            // CUSTOM is documented as IUnknown. Ask that object for our private
            // interface separately; the host property getter need not forward it.
            Ref<IUnknown> custom;
            entry->GetValueAsObject(AIMP_PLAYBACKQUEUEITEM_PROPID_CUSTOM, IID_IUnknown, custom.out());
            token = query<IUnknown>(custom.get(), iid_queue_token);
        }
    }
    if (token) {
        const auto* context = static_cast<QueueToken*>(token.get());
        if (history_navigation) *history_navigation = context->history_navigation;
        return context->value;
    }
    return {};
}

class Plugin final : public IAIMPPlugin, public IAIMPExtensionPlaybackQueue, public IAIMPExternalSettingsDialog, public IAIMPMessageHook {
    friend struct PluginChecks;
    std::atomic<ULONG> references_{1};
    Ref<IAIMPCore> core_;
    Ref<IAIMPServicePlaylistManager> playlists_;
    Ref<IAIMPServiceMessageDispatcher> messages_;
    Ref<IAIMPServicePlaybackQueue2> queue_;
    Ref<IAIMPServicePlayer> player_;
    std::recursive_mutex mutex_;
    ignorant::Weights weights_;
    ignorant::WeightStorage storage_;
    std::vector<std::filesystem::path> music_folders_;
    std::wstring storage_error_;
    Ref<IAIMPPlaylist> editor_playlist_;
    HWND storage_dialog_ = nullptr;
    TrackTable track_table_;
    bool editor_selection_pending_ = false;
    std::filesystem::path profile_dir_;
    std::filesystem::path preferences_file_;
    std::filesystem::path log_file_;
    ignorant::PluginLog log_;
    unsigned long long next_occurrence_id_ = 1;
    std::string last_display_;
    bool enabled_ = true;
    bool finite_ = false;
    unsigned long long finite_generation_ = 1;
    std::shared_ptr<FinitePass> active_pass_;
    bool pinned_ = true;
    bool side_panel_ = false;
    bool hooked_ = false;
    bool shutting_down_ = false;
    bool queue_refresh_pending_ = false;
    bool awaiting_stream_start_ = false;
    int cooldown_ = 3;
    bool cooldown_qualified_only_ = false;
    std::string cooldown_record_;
    std::uint64_t cooldown_session_ = 0;
    ignorant::ListeningObserver cooldown_observer_{[this](const ignorant::StatRecord& r) {
        if (r.plays && cooldown_record_ != r.session+std::to_string(r.started)) {
            cooldown_record_ = r.session+std::to_string(r.started);
            if (cooldown_qualified_only_) {
                recent_tracks_.push_back(r.key);
                if (recent_tracks_.size()>10000) recent_tracks_.pop_front();
                changed();
            }
        }
    }};
    double minimum_weight_ = 1.0;
    std::deque<std::string> recent_tracks_;
    Ref<IAIMPPlaylistItem> prepared_track_;
    ignorant::CooldownPool cooldown_preview_;
    bool cooldown_preview_ready_ = false;
    std::wstring preferences_error_;
    MonitorWindow monitor_;
    HWND rules_dialog_=nullptr;
    SettingsWindow settings_window_;
    bool share_settings_=false;
    std::filesystem::path shared_root_;
    std::map<std::string,double> shared_before_;
    bool shared_exists_=false;
    struct SharedEdit { double before, after; };
    std::map<std::string, SharedEdit> shared_edits_;
    std::map<std::string, double> shared_local_;
    bool applying_shared_ = false;
    ULONGLONG next_shared_poll_ = 0;

    ignorant::SharedSettings common_settings() const {
        ignorant::SharedSettings value;
        value.default_weight = weights_.fallback();
        value.minimum = minimum_weight_;
        value.cooldown = cooldown_;
        value.cooldown_qualified_only = cooldown_qualified_only_;
        value.finite = finite_;
        value.learning = statistics_.options;
        return value;
    }

    void check_shared_conflicts(const std::filesystem::path& root) {
        for (const auto& entry : std::filesystem::directory_iterator(root)) {
            if (entry.path().filename().wstring().rfind(L"IgnorantShuffle.settings.sync-conflict", 0) == 0)
                throw std::runtime_error("Resolve the Syncthing settings conflict before publishing");
        }
    }

    void sync_shared_settings() {
        if (!share_settings_ || music_folders_.empty()) return;
        const auto root = music_folders_.front();
        const auto file = root / ignorant::shared_settings_filename;
        if (shared_root_ != root && !shared_edits_.empty())
            throw std::runtime_error("An unsynced edit belongs to another music folder");
        if (!shared_edits_.empty()) {
            check_shared_conflicts(root);
            const bool exists = std::filesystem::exists(file);
            if (!exists && std::filesystem::exists(file.wstring() + L".bak"))
                throw std::runtime_error("Restore the shared settings backup before publishing");
            ignorant::Weights values;
            values.load(file);
            const auto before = values.entries();
            if (exists) {
                const auto canonical = ignorant::SharedSettings::decode(values).encode();
                for (const auto& [key, edit] : shared_edits_) {
                    const auto current = canonical.entries().at(key);
                    if (current != edit.before && current != edit.after)
                        throw std::runtime_error("Shared setting changed on another device: " + key);
                    values.set(key, edit.after);
                }
            } else {
                if (shared_exists_) throw std::runtime_error("Shared settings file is missing");
                values = common_settings().encode();
            }
            if (!exists || values.entries() != before) {
                ignorant::Weights check;
                check.load(file);
                if (std::filesystem::exists(file) != exists || check.entries() != before)
                    throw std::runtime_error("Shared settings changed during save");
                if (exists) std::filesystem::copy_file(file, file.wstring() + L".bak", std::filesystem::copy_options::overwrite_existing);
                values.save(file);
            }
            shared_edits_.clear();
            reload_shared_settings();
            return;
        }
        ignorant::Weights remote;
        remote.load(file);
        if (root != shared_root_ || std::filesystem::exists(file) != shared_exists_ ||
            remote.entries() != shared_before_) reload_shared_settings();
    }

    void check_shared_settings() {
        try { sync_shared_settings(); }
        catch (const std::exception& error) {
            settings_window_.feedback(from_utf8(error.what()));
        }
    }

    void reload_shared_settings() {
        if(!share_settings_)return;
        if(music_folders_.empty())throw std::runtime_error("Choose a music folder first");
        const auto root=music_folders_.front();const auto file=root/ignorant::shared_settings_filename;
        if(!std::filesystem::exists(file) && std::filesystem::exists(file.wstring()+L".bak"))throw std::runtime_error("Restore the shared settings backup before reloading");
        ignorant::Weights values;values.load(file);
        const bool exists=std::filesystem::exists(file);
        if(exists){
            const auto value=ignorant::SharedSettings::decode(values);
            weights_.set_default(value.default_weight);minimum_weight_=value.minimum;cooldown_=value.cooldown;if(cooldown_qualified_only_!=value.cooldown_qualified_only)recent_tracks_.clear();cooldown_qualified_only_=value.cooldown_qualified_only;
            const bool changed_finite=finite_!=value.finite;finite_=value.finite;
            statistics_.options=value.learning;statistics_.options_changed();
            if(changed_finite){reset_finite_progress();}
            applying_shared_ = true;
            save_preferences();
            applying_shared_ = false;
            changed();refresh_cooldown_preview();update_monitor();
            if (rules_dialog_) refresh_rules_controls(rules_dialog_);
            if (storage_dialog_) refresh_storage_controls(storage_dialog_);
        }
        shared_root_=root;shared_before_=values.entries();shared_exists_=exists;
        shared_local_ = common_settings().encode().entries();
        settings_window_.feedback(exists?L"Shared settings loaded.":L"No shared file yet. Publish current settings to create it.");
    }
    void publish_shared_settings() {
        if(!share_settings_)throw std::runtime_error("Enable shared settings first");
        if(music_folders_.empty() || shared_root_!=music_folders_.front())throw std::runtime_error("Reload shared settings before publishing");
        if (!shared_edits_.empty()) { sync_shared_settings(); return; }
        check_shared_conflicts(shared_root_);
        const auto file=shared_root_/ignorant::shared_settings_filename;
        ignorant::Weights before;before.load(file);
        if(std::filesystem::exists(file)!=shared_exists_ || before.entries()!=shared_before_)throw std::runtime_error("Settings changed on another device. Reload before publishing");
        ignorant::SharedSettings value;value.default_weight=weights_.fallback();value.minimum=minimum_weight_;value.cooldown=cooldown_;value.cooldown_qualified_only=cooldown_qualified_only_;value.finite=finite_;value.learning=statistics_.options;
        auto values=before;const auto encoded=value.encode();for(const auto& entry:encoded.entries())values.set(entry.first,entry.second);
        if(!shared_exists_ || values.entries()!=before.entries()) {
            if(shared_exists_)std::filesystem::copy_file(file,file.wstring()+L".bak",std::filesystem::copy_options::overwrite_existing);
            values.save(file);shared_before_=values.entries();shared_exists_=true;
        }
        shared_local_ = value.encode().entries();
        settings_window_.feedback(L"Shared settings published. Sync the file with your music.");
    }
    ignorant::LibraryStatistics statistics_;
    std::uint64_t session_rolls_ = 0;
    bool sum_device_rolls_ = true;
    ignorant::WeightStorage adjustment_storage_;
    double learning_score_before_=0;
    std::wstring learning_notice_;
    std::vector<std::string> learning_keys_;
    std::map<std::string,double> learning_before_;

    StatisticsWindow statistics_window_;
    std::string statistics_origin_="windows-"+ignorant::statistics_guid();
    bool selected_replay_=false, selected_automatic_=false;
    std::uint64_t manual_switch_until_=0;
    bool manual_backward_=false;
    std::shared_ptr<FinitePass> counted_pass_;
    bool counted_pass_end_=false;

    ignorant::UpdateClient updater_;
    ignorant::UpdateLauncher update_launcher_;
    std::string update_repository_ = ignorant::default_update_repository;
    bool auto_updates_ = true, install_requested_ = false;
    ULONGLONG next_update_check_ = 0;
    int update_interval_minutes_ = 1440;
    HWND update_dialog_ = nullptr;
    std::string last_update_status_;
    std::mt19937_64 random_{std::random_device{}()};
    bool registered_ = false;
    HWND dialog_ = nullptr;
    RECT editor_client_{};std::vector<std::pair<HWND,RECT>> editor_geometry_;
    std::vector<std::string> visible_tracks_;
    // Bounded occurrence history also keeps prefetched answers stable.
    std::deque<std::shared_ptr<Occurrence>> history_;
    std::shared_ptr<Occurrence> playing_;
    std::shared_ptr<Occurrence> audible_;
    std::shared_ptr<Occurrence> cursor_source_;
    std::shared_ptr<Occurrence> beginning_;

    static std::string describe_item(IUnknown* object) {
        try {
            std::ostringstream text;
            text << "object=" << static_cast<void*>(object);
            auto item = query<IAIMPPlaylistItem>(object, IID_IAIMPPlaylistItem);
            if (item) text << " track=\"" << track_key(item.get()) << '"';
            return text.str();
        } catch (...) { return "object=<unavailable>"; }
    }
    static std::string context_id(const std::shared_ptr<Occurrence>& occurrence) {
        return occurrence ? std::to_string(occurrence->id) : "none";
    }

    void save_preferences() {
        if (preferences_file_.empty()) return;
        auto write_changed=[&](const wchar_t* section,const wchar_t* key,const wchar_t* value,const wchar_t* file) {
            // Read before writing so moving the monitor does not rewrite every preference.
            std::vector<wchar_t> old(32768);
            GetPrivateProfileStringW(section,key,L"\x1",old.data(),static_cast<DWORD>(old.size()),file);
            return std::wstring(old.data())==value || WritePrivateProfileStringW(section,key,value,file)!=FALSE;
        };
        bool sharing_saved=write_changed(L"Sharing",L"Enabled",share_settings_?L"1":L"0",preferences_file_.c_str());
        bool success = write_changed(L"Monitor", L"Enabled", enabled_ ? L"1" : L"0", preferences_file_.c_str()) != FALSE;
        success = (write_changed(L"Updates",L"IntervalMinutes",std::to_wstring(update_interval_minutes_).c_str(),preferences_file_.c_str())!=FALSE) && success;
        success = (write_changed(L"Updates", L"Automatic", auto_updates_ ? L"1" : L"0", preferences_file_.c_str()) != FALSE) && success;
        success = (write_changed(L"Updates", L"Repository", from_utf8(update_repository_).c_str(), preferences_file_.c_str()) != FALSE) && success;
        success = (write_changed(L"Monitor", L"Pinned", pinned_ ? L"1" : L"0", preferences_file_.c_str()) != FALSE) && success;
        success = (write_changed(L"Monitor", L"Attached", side_panel_ ? L"1" : L"0", preferences_file_.c_str()) != FALSE) && success;
        success = (write_changed(L"Monitor", L"CooldownTracks", std::to_wstring(cooldown_).c_str(), preferences_file_.c_str()) != FALSE) && success;
        success = (write_changed(L"Shuffle", L"FinitePlaylist", finite_ ? L"1" : L"0", preferences_file_.c_str()) != FALSE) && success;
        success = (write_changed(L"Shuffle", L"DefaultWeight", weight_text(weights_.fallback()).c_str(), preferences_file_.c_str()) != FALSE) && success;
        success = (write_changed(L"Shuffle", L"MinimumWeight", weight_text(minimum_weight_).c_str(), preferences_file_.c_str()) != FALSE) && success;
        auto save=[&](const wchar_t* section,const wchar_t* key,const std::wstring& value) {success=(write_changed(section,key,value.c_str(),preferences_file_.c_str())!=FALSE)&&success;};
        save(L"Monitor",L"CooldownQualifiedOnly",cooldown_qualified_only_?L"1":L"0");
        const auto& o=statistics_.options;
        save(L"Statistics",L"Device",from_utf8(statistics_origin_));save(L"Statistics",L"Collecting",statistics_.collecting?L"1":L"0");
        save(L"Statistics",L"SumDeviceRolls",sum_device_rolls_?L"1":L"0");
        for(const auto& option:std::vector<std::pair<const wchar_t*,bool>>{{L"Persist",o.persist},{L"Balance",o.balance},{L"Smart",o.smart},{L"Skips",o.skips},{L"Completions",o.completions},{L"Replays",o.replays},{L"Volume",o.volume}})save(L"Learning",option.first,option.second?L"1":L"0");
        save(L"Learning",L"BalanceStrength",weight_text(o.balance_strength));save(L"Learning",L"Strength",weight_text(o.strength));save(L"Learning",L"Limit",weight_text(o.limit));
        std::wstring roots;
        for (const auto& root : music_folders_) { if (!roots.empty()) roots += L"|"; roots += root.wstring(); }
        success = (write_changed(L"Storage", L"MusicRoots", roots.c_str(), preferences_file_.c_str()) != FALSE) && success;
        RECT rectangle{};
        if (monitor_.handle()) {
            rectangle = monitor_.saved_bounds();
            success = (write_changed(L"Monitor", L"X", std::to_wstring(rectangle.left).c_str(), preferences_file_.c_str()) != FALSE) && success;
            success = (write_changed(L"Monitor", L"Y", std::to_wstring(rectangle.top).c_str(), preferences_file_.c_str()) != FALSE) && success;
            success = (write_changed(L"Monitor", L"Width", std::to_wstring(rectangle.right - rectangle.left).c_str(), preferences_file_.c_str()) != FALSE) && success;
            success = (write_changed(L"Monitor", L"Height", std::to_wstring(rectangle.bottom - rectangle.top).c_str(), preferences_file_.c_str()) != FALSE) && success;
        }
        preferences_error_ = (success && sharing_saved) ? L"" : L"Could not save window preferences; changes apply to this session.";
        if (!success || !sharing_saved) log_.write("preferences.error", "Could not save preferences.ini");
        if (!applying_shared_ && share_settings_ && !music_folders_.empty() &&
            shared_root_ == music_folders_.front() && !shared_local_.empty()) {
            const auto current = common_settings().encode();
            for (const auto& [key, value] : current.entries()) {
                const auto old = shared_local_.at(key);
                if (value == old) continue;
                const auto [edit, inserted] = shared_edits_.try_emplace(key, SharedEdit{old, value});
                if (!inserted) edit->second.after = value;
            }
            shared_local_ = current.entries();
            if (!shared_edits_.empty()) check_shared_settings();
        }
    }
    void load_preferences() {
        if (preferences_file_.empty()) return;
        share_settings_=GetPrivateProfileIntW(L"Sharing",L"Enabled",0,preferences_file_.c_str())!=0;
        wchar_t device[256]{};GetPrivateProfileStringW(L"Statistics",L"Device",L"",device,256,preferences_file_.c_str());
        statistics_origin_=utf8(device);
        try {ignorant::statistics_shard(statistics_origin_);}catch(...) {statistics_origin_="windows-"+ignorant::statistics_guid();}
        statistics_.collecting=GetPrivateProfileIntW(L"Statistics",L"Collecting",1,preferences_file_.c_str())!=0;
        sum_device_rolls_=GetPrivateProfileIntW(L"Statistics",L"SumDeviceRolls",1,preferences_file_.c_str())!=0;
        auto& learning=statistics_.options;
        auto flag=[&](const wchar_t* key,bool fallback){return GetPrivateProfileIntW(L"Learning",key,fallback?1:0,preferences_file_.c_str())!=0;};
        learning.persist=flag(L"Persist",false);learning.balance=flag(L"Balance",false);learning.smart=flag(L"Smart",false);learning.skips=flag(L"Skips",true);learning.completions=flag(L"Completions",true);learning.replays=flag(L"Replays",true);learning.volume=flag(L"Volume",true);
        auto number=[&](const wchar_t* key,const wchar_t* fallback){wchar_t value[128]{};GetPrivateProfileStringW(L"Learning",key,fallback,value,128,preferences_file_.c_str());return parse_custom_weight(value);};
        try {learning.balance_strength=number(L"BalanceStrength",L"1");learning.strength=number(L"Strength",L"1");learning.limit=number(L"Limit",L"0.15");learning.validate();}
        catch(const std::exception& e){learning.balance_strength=1;learning.strength=1;learning.limit=.15;log_.write("preferences.learning.error",e.what());}
        update_interval_minutes_=static_cast<int>(GetPrivateProfileIntW(L"Updates",L"IntervalMinutes",1440,preferences_file_.c_str()));
        if(update_interval_minutes_<1 || update_interval_minutes_>10080)update_interval_minutes_=1440;
        auto_updates_ = GetPrivateProfileIntW(L"Updates", L"Automatic", 1, preferences_file_.c_str()) != 0;
        wchar_t repository[512]{};
        GetPrivateProfileStringW(L"Updates", L"Repository", from_utf8(ignorant::default_update_repository).c_str(), repository, 512, preferences_file_.c_str());
        try {
            update_repository_ = ignorant::normalize_repository(utf8(repository));
            // Early placeholder builds may have saved an empty source. Let a
            // later published build supply its default without manual migration.
            if (update_repository_.empty()) update_repository_ = ignorant::normalize_repository(ignorant::default_update_repository);
        }
        catch (const std::exception& error) { update_repository_.clear(); log_.write("updates.source.error", error.what()); }
        enabled_ = GetPrivateProfileIntW(L"Monitor", L"Enabled", 1, preferences_file_.c_str()) != 0;
        pinned_ = GetPrivateProfileIntW(L"Monitor", L"Pinned", 1, preferences_file_.c_str()) != 0;
        side_panel_ = GetPrivateProfileIntW(L"Monitor", L"Attached", 0, preferences_file_.c_str()) != 0;
        cooldown_qualified_only_ = GetPrivateProfileIntW(L"Monitor", L"CooldownQualifiedOnly", 0, preferences_file_.c_str()) != 0;
        cooldown_ = std::clamp(static_cast<int>(GetPrivateProfileIntW(L"Monitor", L"CooldownTracks", 3, preferences_file_.c_str())), 0, 10000);
        finite_ = GetPrivateProfileIntW(L"Shuffle", L"FinitePlaylist", 0, preferences_file_.c_str()) != 0;
        wchar_t fallback[512]{};
        GetPrivateProfileStringW(L"Shuffle", L"DefaultWeight", L"5", fallback, 512, preferences_file_.c_str());
        try { weights_.set_default(parse_custom_weight(fallback)); }
        catch (const std::exception& error) {
            weights_.set_default(ignorant::default_weight);
            preferences_error_ = L"Invalid default weight in preferences.ini; using 5. Change it in Weight storage.";
            log_.write("preferences.default_weight.error", error.what());
        }
        wchar_t minimum[512]{};
        GetPrivateProfileStringW(L"Shuffle", L"MinimumWeight", L"1", minimum, 512, preferences_file_.c_str());
        try { minimum_weight_ = parse_minimum_weight(minimum); }
        catch (const std::exception& error) {
            minimum_weight_ = 1.0;
            if (!preferences_error_.empty()) preferences_error_ += L"\r\n";
            preferences_error_ += L"Invalid minimum weight in preferences.ini; using 1. Change it in Weight storage.";
            log_.write("preferences.minimum_weight.error", error.what());
        }
        wchar_t folder[32768]{};
        GetPrivateProfileStringW(L"Storage", L"MusicFolder", L"", folder, 32768, preferences_file_.c_str());
        wchar_t roots[32768]{};
        GetPrivateProfileStringW(L"Storage", L"MusicRoots", folder, roots, static_cast<DWORD>(std::size(roots)), preferences_file_.c_str());
        music_folders_ = parse_roots(roots, L'|');
    }
    static std::vector<std::filesystem::path> parse_roots(const std::wstring& text, wchar_t separator = L'\n') {
        std::vector<std::filesystem::path> result;
        std::wistringstream lines(text); std::wstring line;
        while (std::getline(lines, line, separator)) {
            const auto first = line.find_first_not_of(L" \r\n\t"), last = line.find_last_not_of(L" \r\n\t");
            if (first != std::wstring::npos) result.emplace_back(line.substr(first, last - first + 1));
        }
        return result;
    }
    ignorant::WeightValue effective_weight(const std::string& track) {
        if (!storage_error_.empty()) throw std::runtime_error(utf8(storage_error_));
        try { return storage_.resolve(weights_, track); }
        catch (const std::exception& error) {
            storage_error_ = from_utf8(error.what());
            log_.write("storage.error", error.what()); request_monitor_update(); throw;
        }
    }
    void set_storage(const std::vector<std::filesystem::path>& roots) {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        ignorant::WeightStorage next;
        try { next.configure(roots); adjustment_storage_.configure(roots,"IgnorantShuffle.adjustments.tsv"); }
        catch (const std::exception& error) { storage_error_ = from_utf8(error.what()); request_monitor_update(); throw; }
        storage_ = std::move(next); music_folders_ = storage_.roots(); storage_error_.clear();
        statistics_.configure(statistics_origin_,profile_dir_/L"statistics-cache",music_folders_);statistics_.poll(true);seed_adjustments();
        save_preferences(); changed(); refresh_cooldown_preview(); update_monitor();
        log_.write("storage.configure", "music_roots=" + std::to_string(roots.size()));
    }
    void set_track_weight(const std::string& track, int value) {
        if (value < 0 || value > 10) throw std::runtime_error("Enter a weight from 0 to 10.");
        storage_.set_many({track}, value);
        changed(); refresh_cooldown_preview();
        log_.write("weights.current", "weight=" + std::to_string(value) + " track=" + track);
    }
    bool playlist_completed_ = false;
    void reset_finite_progress() {
        active_pass_.reset(); playlist_completed_ = false; ++finite_generation_;
    }
    void set_finite(bool enabled) {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        if (finite_ == enabled) return;
        finite_ = enabled; reset_finite_progress();
        save_preferences(); changed(); refresh_cooldown_preview(); update_monitor();
        log_.write("shuffle.finite", "enabled=" + std::to_string(enabled));
    }
    std::shared_ptr<FinitePass> new_pass(const Ref<IAIMPPlaylist>& playlist) {
        auto pass = std::make_shared<FinitePass>();
        pass->generation = finite_generation_; pass->playlist = playlist; return pass;
    }
    void ensure_pass(const std::shared_ptr<Occurrence>& source, const Ref<IAIMPPlaylist>& playlist) {
        if (!source->pass || source->pass->generation != finite_generation_ || !same_object(source->pass->playlist.get(), playlist.get())) {
            source->pass = source->item && active_pass_ && active_pass_->generation == finite_generation_ && same_object(active_pass_->playlist.get(), playlist.get())
                ? active_pass_ : new_pass(playlist);
            source->pass_path.reset();
        }
        if (!source->pass_path) {
            source->pass_path = std::make_shared<std::vector<std::string>>();
            if (source->item) source->pass_path->push_back(track_key(source->item.get()));
            source->pass_position = source->pass_path->size();
        }
    }
    std::vector<std::string> projected_pass(const std::shared_ptr<Occurrence>& source) {
        std::vector<std::string> played(source->pass->played.begin(), source->pass->played.end());
        // Keep the projected prefix independently of bounded occurrence history.
        // AIMP may probe more than 256 future items before any stream starts.
        played.insert(played.end(), source->pass_path->begin(), source->pass_path->begin() + source->pass_position);
        return played;
    }
    void commit_finite_start(const Ref<IAIMPPlaylistItem>& item) {
        if (!cycle_mode() || !weighted_active() || !item) return;
        const auto playlist = playlist_for(item.get());
        if (!playlist) return;
        if (audible_) { ensure_pass(audible_, playlist); active_pass_ = audible_->pass; }
        else if (!active_pass_ || !same_object(active_pass_->playlist.get(), playlist.get())) active_pass_ = new_pass(playlist);
        const auto key = track_key(item.get());
        if(counted_pass_!=active_pass_) {counted_pass_=active_pass_;counted_pass_end_=false;statistics_.counter("pass_started",key);}
        if (!key.empty()) active_pass_->played.insert(key);
        std::set<std::string> eligible;
        for(int i=0;i<playlist->GetItemCount();++i){Ref<IAIMPPlaylistItem> entry;if(SUCCEEDED(playlist->GetItem(i,IID_IAIMPPlaylistItem,entry.out())) && entry){const auto k=track_key(entry.get());if(selection_weight(effective_weight(k).weight)>0)eligible.insert(k);}}
        if(!counted_pass_end_ && !eligible.empty() && std::all_of(eligible.begin(),eligible.end(),[&](const auto& k){return active_pass_->played.count(k)>0;})){counted_pass_end_=true;statistics_.counter("pass_completed",key);}
        log_.write("shuffle.finite.played", "count=" + std::to_string(active_pass_->played.size()) + " track=" + key);
    }
    void set_cooldown(int tracks) {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        if (tracks < 0 || tracks > 10000) throw std::runtime_error("Cooldown must be from 0 to 10000 tracks.");
        cooldown_ = tracks;
        save_preferences();
        refresh_cooldown_preview();
        log_.write("cooldown.setting", "tracks=" + std::to_string(cooldown_));
        changed();
        update_monitor();
    }
    // Only confirmed stream starts advance the real listening history. Future
    // queue requests project their pending predecessors without committing them.
    std::vector<std::string> projected_recent(const std::shared_ptr<Occurrence>& source) {
        std::vector<std::string> recent(recent_tracks_.begin(), recent_tracks_.end()), pending;
        if(cooldown_qualified_only_) return recent;
        auto node = source;
        for (std::size_t depth = 0; node && node != audible_ && depth < 256; ++depth) {
            if (!node->item || !node->planned) break;
            pending.push_back(track_key(node->item.get()));
            if (node->started) break; // A prepared/manual/Previous playback boundary.
            node = node->previous.lock();
        }
        recent.insert(recent.end(), pending.rbegin(), pending.rend());
        return recent;
    }
    void refresh_cooldown_preview() {
        if (cycle_mode()) { cooldown_preview_ready_ = false; return; }
        auto current = current_track();
        auto playlist = playlist_for(current.get());
        cooldown_preview_ready_ = false;
        if (!playlist) return;
        std::vector<std::string> keys;
        std::vector<double> weights;
        for (int i = 0; i < playlist->GetItemCount(); ++i) {
            Ref<IAIMPPlaylistItem> item;
            if (FAILED(playlist->GetItem(i, IID_IAIMPPlaylistItem, item.out())) || !item) continue;
            const auto key = track_key(item.get());
            if (key.empty()) continue;
            keys.push_back(key);
        }
        const auto mean=statistics_.mean(keys);
        for (const auto& key : keys) weights.push_back(learned_weight(key,mean));
        cooldown_preview_ = ignorant::cooldown_pool(keys, weights, projected_recent(audible_), cooldown_);
        cooldown_preview_ready_ = true;
    }
    std::wstring cooldown_status(const ignorant::CooldownPool* pool) const {
        if (cycle_mode()) return L"Cooldown paused - each eligible filename plays once per pass.";
        if (!cooldown_) return L"Cooldown off - tracks can repeat immediately.";
        if (!pool) return L"Cooldown: " + std::to_wstring(cooldown_) + L" tracks. Waiting for a playlist.";
        if (pool->fallback) return L"Playlist too short: " + std::to_wstring(pool->distinct_positive) +
            L" eligible tracks; need " + std::to_wstring(cooldown_ + 1) + L". Using weighted shuffle without cooldown.";
        if (!pool->distinct_positive) return L"No tracks meet the minimum eligible weight.";
        return L"Cooldown: " + std::to_wstring(cooldown_) + (cooldown_qualified_only_?L" other qualified listens before a repeat. Cooling down: ":L" other tracks before a repeat. Cooling down: ") + std::to_wstring(pool->blocked) + L".";
    }
    void set_enabled(bool enabled) {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        if (enabled_ == enabled) return;
        enabled_ = enabled;
        reset_finite_progress();
        log_.write("plugin.toggle", enabled ? "enabled=1" : "enabled=0");
        history_.clear(); playing_.reset(); audible_.reset(); cursor_source_.reset(); beginning_.reset();
        queue_refresh_pending_ = false;
        awaiting_stream_start_ = false;
        save_preferences();
        changed();
        update_monitor();
    }
    void request_monitor_update() {
        if (monitor_.handle()) PostMessageW(monitor_.handle(), WM_APP + 1, 0, 0);
    }
    static std::wstring track_label(IAIMPPlaylistItem* item) {
        auto label = wide(string_property(item, AIMP_PLAYLISTITEM_PROPID_DISPLAYTEXT).get());
        if (label.empty()) label = wide(string_property(item, AIMP_PLAYLISTITEM_PROPID_FILENAME).get());
        return label.empty() ? L"Unknown track" : label;
    }
    Ref<IAIMPPlaylistItem> current_track() {
        Ref<IAIMPPlaylistItem> current;
        if (player_) {
            if (player_->GetState() != AIMP_PLAYER_STATE_STOPPED) player_->GetPlaylistItem(current.put());
        } else if (audible_) current = audible_->item;
        else if (playing_) current = playing_->item;
        return current;
    }
    void apply_current_weight(int weight) {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        auto current = current_track();
        if (!current) throw std::runtime_error("No track is currently playing.");
        const auto key = track_key(current.get());
        set_track_weight(key, weight);
        update_monitor();
    }
    void reroll_next() {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        auto current = current_track();
        if (!current || !weighted_active() || awaiting_stream_start_) return;
        auto playlist = playlist_for(current.get());
        if (!playlist) return;
        auto source = source_for(current.get(), AIMP_PLAYBACKQUEUE_FLAGS_START_FROM_ITEM, playlist);
        cursor_source_ = source;
        auto previous_choice = source->next.lock();
        log_.write("queue.reroll.request", "source=" + context_id(source) + " previous_choice=" + context_id(previous_choice));
        // Prepare the replacement before notifying AIMP, so its first rebuild
        // request sees this same choice instead of drawing a second one.
        changed(false, false);
        choose_next(source, playlist, previous_choice ? previous_choice->item : Ref<IAIMPPlaylistItem>{}, true);
        count_next_roll(source);
        statistics_.counter("reroll",track_key(current.get()));
        if (queue_) queue_->NotifyChanged(static_cast<IAIMPExtensionPlaybackQueue*>(this));
        request_monitor_update();
        update_monitor();
    }
    MonitorState monitor_state() {
        MonitorState state;
        state.enabled = enabled_;
        state.pinned = pinned_;
        state.attached = side_panel_;
        state.finite = finite_;
        state.roll_number = statistics_.collecting && !music_folders_.empty() ? statistics_.roll_total(sum_device_rolls_) : session_rolls_;
        state.cooldown = cooldown_;
        state.cooldown_status = cooldown_status(cooldown_preview_ready_ ? &cooldown_preview_ : nullptr);
        const auto shuffle = shuffle_enabled();
        state.mode = !enabled_ ? L"Off - AIMP controls track order." : shuffle ? L"Active - weighted shuffle chooses the next track." : L"On, waiting - turn AIMP Shuffle on to activate.";
        if (repeat_track()) state.mode = L"Repeat Track";
        else if (enabled_ && shuffle) state.mode = finite_ ? L"Play Playlist Once" : repeat_playlist() ? L"Repeat Playlist" : L"Nonstop Shuffle";
        state.notice = preferences_error_.empty() ? L"Minimum eligible weight: " + weight_text(minimum_weight_) + L". AIMP's manual queue and repeat settings can take priority." : preferences_error_;
        if (!log_.error().empty()) state.notice = L"Logging unavailable: " + from_utf8(log_.error());
        auto current = current_track();
        state.can_set_weight = current && storage_.target(track_key(current.get())).has_value();
        state.can_reroll = weighted_active() && current && !awaiting_stream_start_;
        state.current_track = current ? track_label(current.get()) : L"Nothing playing";
        if (current) state.current_key = wide(string_property(current.get(), AIMP_PLAYLISTITEM_PROPID_FILENAME).get());
        std::wostringstream weight;
        if (current) {
            try {
                const auto key = track_key(current.get());
                                const auto actual = effective_weight(key);
                const auto editing = effective_weight(key);
                weight << L"Current weight: " << weight_summary(key);
                weight << (actual.file.empty() ? L" (default)" : L" (music root)");

                if (editing.weight <= 10 && editing.weight == std::floor(editing.weight)) state.selected_weight = static_cast<int>(editing.weight);
                if (actual.weight < minimum_weight_) weight << L" (excluded)";
                else if (actual.weight > 10) weight << L" (custom)";
            } catch (const std::exception&) { weight << L"Weight unavailable"; state.can_set_weight = false; }
        } else weight << L"Current weight: -";
        state.current_weight = weight.str();
        if (!storage_error_.empty()) {
            state.notice = L"Shared weights error: " + storage_error_;
            state.next_track = L"Weighted selection stopped - check Weight storage";
            state.decision = L"Fix the music-root file or folder access, then Apply / reload.";
            state.can_reroll = false; return state;
        }
        state.next_track = L"Waiting for AIMP to request a track";
        state.decision = L"Each chance is proportional to eligible weight.\r\nWeight 0 is always excluded.";
        if (!weighted_active()) {
            state.next_track = repeat_track() ? L"AIMP is repeating the current track" : L"AIMP controls the next track";
            state.decision = repeat_track() ? L"Weighted switching resumes when Repeat Track is off." : !enabled_ ? L"Enable weighted shuffle to use track weights." : L"Weighted decisions begin when AIMP Shuffle is on.";
            return state;
        }
        // Read the decision for the currently playing occurrence, never the last
        // callback (which may be a second track being prefetched by AIMP).
        auto source = cursor_source_ && current && same_object(cursor_source_->item.get(), current.get()) ? cursor_source_ : nullptr;
        if (!source && audible_ && current && same_object(audible_->item.get(), current.get())) source = audible_;
        if (!source && playing_ && current && same_object(playing_->item.get(), current.get())) source = playing_;
        if (!source && current) {
            for (auto it = history_.rbegin(); it != history_.rend(); ++it)
                if ((*it)->started && same_object((*it)->item.get(), current.get())) { source = *it; break; }
        }
        if (!current) {
            if (beginning_ && beginning_->decision_ready) source = beginning_;
            else if (playing_ && playing_->decision_ready && !playing_->decision.index) source = playing_;
        }
        if (playlist_completed_) {
            state.next_track = L"Playlist completed";
            state.decision = L"Playback stopped after one weighted pass.";
            return state;
        }
        if (!source || !source->decision_ready) return state;
        state.cooldown_status = cooldown_status(&source->cooldown);
        const auto& decision = source->decision;
        auto next = source->next.lock();
        std::wostringstream explanation;
        if (cycle_mode()) {
            explanation << L"Already played: " << source->finite_pool.played << L" / " << source->finite_pool.positive
                << L" | Remaining: " << source->finite_pool.positive - source->finite_pool.played << L"\r\n";
            if (source->pass_end) {
                if (next) explanation << L"Playlist complete - repeating with a fresh weighted pass.\r\n";
                else explanation << (source->end_action == 2 ? L"Playlist complete - AIMP is set to stop.\r\n" : L"Playlist complete - no eligible tracks to continue.\r\n");
            }
        }
        if (!decision.index) {
            state.next_track = cycle_mode() && source->pass_end ? L"Playlist complete - playback will stop" : L"No eligible tracks - playback will stop";
            if (cycle_mode()) state.can_reroll = false;
            explanation << L"Eligible: 0 | Below minimum excluded: " << decision.excluded;
            explanation << L"\r\nCooling down: " << source->cooldown.blocked;
        } else if (next) {
            state.next_track = track_label(next->item.get());
            if (source->rerolled) explanation << L"Reroll | ";
            explanation << L"Weight: " << std::setprecision(8) << decision.weight << L" | Chance: " << std::fixed << std::setprecision(2) << decision.probability * 100 << L"%\r\n";
            explanation << L"Eligible: " << decision.eligible << L" | Below minimum excluded: " << decision.excluded << L"\r\n";
            explanation << L"Cooling down: " << source->cooldown.blocked << L"\r\n";
            explanation << L"Roll " << decision.draw * 100 << L"% fell in [" << decision.lower * 100 << L"%, " << decision.upper * 100 << L"%).";
        } else return state;
        state.decision = explanation.str();
        return state;
    }
    void update_monitor() {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        if (!shutting_down_ && monitor_.handle()) {
            auto state = monitor_state();
            if (!learning_notice_.empty()) state.decision += L"\r\n" + learning_notice_;
            const auto update = updater_.state();
            state.update_status = update.release ? L"Update available: Windows v" + from_utf8(update.release->version) : L"";
            const auto summary = "playing=" + context_id(playing_) + " current=\"" + utf8(state.current_track) +
                "\" next=\"" + utf8(state.next_track) + "\" cooldown=\"" + utf8(state.cooldown_status) + "\" detail=\"" + utf8(state.decision) + '"';
            if (summary != last_display_) { log_.write("display.change", summary); last_display_ = summary; }
            HWND host = nullptr;
            if (side_panel_ && messages_) messages_->Send(AIMP_MSG_PROPERTY_HWND, AIMP_MPH_MAINFORM, &host);
            if (side_panel_ && (!host || !IsWindow(host)) && storage_error_.empty()) state.notice = L"Waiting for AIMP's main window; the panel is floating for now.";
            monitor_.set_attachment(side_panel_, host);
            monitor_.update(state);
        }
    }
    void flush_queue_refresh() {
        if (!queue_refresh_pending_ || shutting_down_) return;
        queue_refresh_pending_ = false;
        log_.write("queue.refresh.flush", "playing=" + context_id(playing_));
        // New lookahead may already have been calculated after OnSelect. Clear
        // the stale branches without throwing away that fresh decision/display.
        changed(true);
    }
    void check_updates() {
        if (updater_.check(update_repository_)) log_.write("updates.check", "repository=" + update_repository_);
        next_update_check_ = GetTickCount64() + static_cast<ULONGLONG>(update_interval_minutes_) * 60 * 1000;
    }
    std::wstring update_status(const ignorant::UpdateState& state) const {
        if (update_repository_.empty()) return L"Release source not configured";
        if (state.phase == ignorant::UpdatePhase::Unconfigured)
            return auto_updates_ ? L"Waiting to check for updates..." : L"Automatic update checks are off. Use Check now.";
        return from_utf8(state.message);
    }
    void update_tick() {
        if (shutting_down_) return;
        auto state = updater_.state();
        if (auto_updates_ && !update_repository_.empty() && !state.busy() && !install_requested_ && GetTickCount64() >= next_update_check_) {
            check_updates(); state = updater_.state();
        }
        const auto status = utf8(update_status(state));
        if (status != last_update_status_) {
            last_update_status_ = status; log_.write("updates.state", status);
        }
        if (install_requested_ && (state.phase == ignorant::UpdatePhase::Ready || state.phase == ignorant::UpdatePhase::HandedOff)) {
            install_requested_ = false;
            try {
                if (!state.release) throw std::runtime_error("No verified release is ready to install.");
                ignorant::verify_update_package(state.package, *state.release);
                HWND host = nullptr;
                if (messages_) messages_->Send(AIMP_MSG_PROPERTY_HWND, AIMP_MPH_MAINFORM, &host);
                const auto command = ignorant::install_update_package(host, state.package, update_launcher_);
                updater_.handed_off();
                log_.write("updates.install.request", "executable=" + command.executable.u8string() + " package=" + state.package.u8string());
            } catch (const std::exception& error) {
                updater_.install_error(error.what()); log_.write("updates.install.error", error.what());
                MessageBoxA(update_dialog_ ? update_dialog_ : monitor_.handle(), error.what(), "IgnorantShuffle update", MB_OK | MB_ICONERROR);
            }
            state = updater_.state();
        }
        if (state.phase == ignorant::UpdatePhase::Error) install_requested_ = false;
        if (update_dialog_) {
            auto text = update_status(state);
            if (state.phase == ignorant::UpdatePhase::Downloading && state.release)
                text += L"\r\n" + std::to_wstring(state.received / 1024) + L" / " + std::to_wstring(state.release->size / 1024) + L" KB";
            wchar_t previous[2048]{}; GetDlgItemTextW(update_dialog_, IDC_UPDATE_STATUS, previous, 2048);
            if (text != previous) SetDlgItemTextW(update_dialog_, IDC_UPDATE_STATUS, text.c_str());
            EnableWindow(GetDlgItem(update_dialog_, IDC_UPDATE_SAVE), !state.busy());
            EnableWindow(GetDlgItem(update_dialog_, IDC_UPDATE_REPOSITORY), !state.busy());
            EnableWindow(GetDlgItem(update_dialog_, IDC_UPDATE_CHECK), !state.busy() && !update_repository_.empty());
            EnableWindow(GetDlgItem(update_dialog_, IDC_UPDATE_INSTALL), !state.busy() && state.release && state.release->installable());
            const auto install_label = state.phase == ignorant::UpdatePhase::HandedOff || state.phase == ignorant::UpdatePhase::Ready ? L"Open installer again" : L"Download and install";
            wchar_t previous_label[64]{}; GetDlgItemTextW(update_dialog_, IDC_UPDATE_INSTALL, previous_label, 64);
            if (std::wstring(previous_label) != install_label) SetDlgItemTextW(update_dialog_, IDC_UPDATE_INSTALL, install_label);
            EnableWindow(GetDlgItem(update_dialog_, IDC_UPDATE_FOLDER), !state.package.empty());
            EnableWindow(GetDlgItem(update_dialog_, IDC_UPDATE_RELEASE), state.release.has_value());
        }
    }
    static INT_PTR CALLBACK updates_procedure(HWND window, UINT message, WPARAM wparam, LPARAM lparam) {
        auto* self = reinterpret_cast<Plugin*>(GetWindowLongPtrW(window, DWLP_USER));
        try {
            if (message == WM_INITDIALOG) {
                self = reinterpret_cast<Plugin*>(lparam); SetWindowLongPtrW(window, DWLP_USER, lparam);
                self->update_dialog_ = window;
                SetDlgItemTextW(window, IDC_UPDATE_VERSION, (L"Windows " + from_utf8(ignorant::build_version) + L" / Core " + from_utf8(ignorant::core_version)).c_str());
                SetDlgItemTextW(window, IDC_UPDATE_REPOSITORY, from_utf8(self->update_repository_).c_str());
                SendDlgItemMessageW(window, IDC_UPDATE_REPOSITORY, EM_SETLIMITTEXT, 500, 0);
                CheckDlgButton(window, IDC_UPDATE_AUTO, self->auto_updates_ ? BST_CHECKED : BST_UNCHECKED);
                SetDlgItemInt(window,IDC_UPDATE_INTERVAL,self->update_interval_minutes_,FALSE);
                SendDlgItemMessageW(window,IDC_UPDATE_INTERVAL,EM_SETLIMITTEXT,5,0);
                SetTimer(window, 1, 250, nullptr); self->update_tick(); return TRUE;
            }
            if (!self) return FALSE;
            if (message == WM_TIMER) { self->update_tick(); return TRUE; }
            if (message == WM_COMMAND) {
                const auto id = LOWORD(wparam);
                if(HIWORD(wparam)!=BN_CLICKED)return FALSE;
                if (id == IDC_UPDATE_AUTO) {
                    self->auto_updates_ = IsDlgButtonChecked(window, id) == BST_CHECKED;
                    if(self->auto_updates_)self->next_update_check_=0;
                    self->save_preferences();self->settings_window_.feedback(self->auto_updates_?L"Automatic checks enabled: on startup and at the configured interval.":L"Automatic checks disabled.");
                } else if(id==IDC_UPDATE_INTERVAL_SAVE){
                    BOOL valid=FALSE;const auto minutes=GetDlgItemInt(window,IDC_UPDATE_INTERVAL,&valid,FALSE);
                    if(!valid || minutes<1 || minutes>10080)throw std::runtime_error("Check interval must be 1 to 10080 minutes.");
                    self->update_interval_minutes_=static_cast<int>(minutes);
                    self->next_update_check_=GetTickCount64()+static_cast<ULONGLONG>(minutes)*60*1000;
                    self->save_preferences();self->settings_window_.feedback(L"Update interval saved. Startup checks remain enabled whenever automatic checks are on.");
                } else if (id == IDC_UPDATE_SAVE && !self->updater_.state().busy()) {
                    wchar_t value[512]{}; GetDlgItemTextW(window, IDC_UPDATE_REPOSITORY, value, 512);
                    self->update_repository_ = ignorant::normalize_repository(utf8(value));
                    SetDlgItemTextW(window, IDC_UPDATE_REPOSITORY, from_utf8(self->update_repository_).c_str());
                    self->save_preferences(); self->check_updates();
                } else if (id == IDC_UPDATE_CHECK) self->check_updates();
                else if (id == IDC_UPDATE_INSTALL) {
                    const auto state = self->updater_.state();
                    if (state.phase == ignorant::UpdatePhase::Ready || state.phase == ignorant::UpdatePhase::HandedOff) self->install_requested_ = true;
                    else if (!self->profile_dir_.empty()) self->install_requested_ = self->updater_.download(self->profile_dir_ / L"Updates");
                } else if (id == IDC_UPDATE_FOLDER) {
                    const auto state = self->updater_.state();
                    if (!state.package.empty() && reinterpret_cast<INT_PTR>(ShellExecuteW(window, L"open", state.package.parent_path().c_str(), nullptr, nullptr, SW_SHOWNORMAL)) <= 32)
                        throw std::runtime_error("Could not open the saved package folder.");
                } else if (id == IDC_UPDATE_RELEASE) {
                    const auto state = self->updater_.state();
                    if (state.release && reinterpret_cast<INT_PTR>(ShellExecuteW(window, L"open", from_utf8(state.release->page_url).c_str(), nullptr, nullptr, SW_SHOWNORMAL)) <= 32)
                        throw std::runtime_error("Could not open the release page.");
                } else if (id == IDOK || id == IDCANCEL) {
                    if (self->install_requested_) { self->install_requested_ = false; self->updater_.cancel(); }
                    ShowWindow(self->settings_window_.handle(),SW_HIDE); return TRUE;
                }
                self->update_tick(); return TRUE;
            }
            if (message == WM_CLOSE) { SendMessageW(window, WM_COMMAND, IDCANCEL, 0); return TRUE; }
            if (message == WM_DESTROY) { KillTimer(window, 1); self->update_dialog_ = nullptr; return TRUE; }
        } catch (const std::exception& error) {
            if (self) self->log_.write("updates.ui.error", error.what());
            if(self)self->settings_window_.feedback(from_utf8(error.what()));
        }
        return FALSE;
    }
    void show_updates() { show_settings(6); }
    void show_settings(int page=0) {
        settings_window_.on_page=[this](int selected,HWND parent)->HWND {
            if(selected==0) {
                if(!dialog_)CreateDialogParamW(module,MAKEINTRESOURCEW(IDD_SETTINGS),parent,dialog_proc,reinterpret_cast<LPARAM>(this));
                refresh(dialog_);
                return dialog_;
            }
            if(selected==1){
                if(!rules_dialog_)CreateDialogParamW(module,MAKEINTRESOURCEW(IDD_RULES),parent,rules_proc,reinterpret_cast<LPARAM>(this));
                refresh_rules_controls(rules_dialog_);
                return rules_dialog_;
            }
            if(selected==2) {
                if(!storage_dialog_)CreateDialogParamW(module,MAKEINTRESOURCEW(IDD_STORAGE),parent,storage_proc,reinterpret_cast<LPARAM>(this));
                refresh_storage_controls(storage_dialog_);
                return storage_dialog_;
            }
            if(selected>=3 && selected<=5){show_statistics(selected==3?0:selected==4?5:6);return statistics_window_.handle();}
            if(!update_dialog_)CreateDialogParamW(module,MAKEINTRESOURCEW(IDD_UPDATES),parent,updates_procedure,reinterpret_cast<LPARAM>(this));
            SetDlgItemTextW(update_dialog_,IDC_UPDATE_REPOSITORY,from_utf8(update_repository_).c_str());
            CheckDlgButton(update_dialog_,IDC_UPDATE_AUTO,auto_updates_?BST_CHECKED:BST_UNCHECKED);
            SetDlgItemInt(update_dialog_,IDC_UPDATE_INTERVAL,update_interval_minutes_,FALSE);
            return update_dialog_;
        };
        // Viewing settings must not replace local edits with an older shared file.
        // Shared rules are imported at startup, when enabling sharing, or by Reload shared.
        settings_window_.show(module,monitor_.handle(),page);
    }
    void statistics_tick(bool restarted=false) {
        statistics_.poll();if(!player_)return;
        ignorant::ListeningSample sample;sample.elapsed=static_cast<std::int64_t>(GetTickCount64());sample.wall=ignorant::statistics_wall();sample.day=ignorant::statistics_day();
        const auto seconds=static_cast<std::time_t>(sample.wall/1000);std::tm day{};localtime_s(&day,&seconds);day.tm_hour=day.tm_min=day.tm_sec=0;day.tm_isdst=-1;sample.day_start_wall=static_cast<std::int64_t>(std::mktime(&day))*1000;
        const int state=player_->GetState();
        if(state==AIMP_PLAYER_STATE_STOPPED && !restarted && GetTickCount64()<=manual_switch_until_)return;
        sample.playing=state==AIMP_PLAYER_STATE_PLAYING;sample.stopped=state==AIMP_PLAYER_STATE_STOPPED;
        auto current=current_track();std::string key=current?track_key(current.get()):"";
        double position=0,duration=0;float volume=0;
        if(!sample.stopped && (FAILED(player_->GetPosition(&position)) || !std::isfinite(position) || position<0 || position>1e9)){statistics_.pause(!statistics_.collecting);cooldown_observer_.gap();return;}
        sample.position=static_cast<std::int64_t>(position*1000);
        if(SUCCEEDED(player_->GetDuration(&duration)) && std::isfinite(duration) && duration>0 && duration<1e9)sample.duration=static_cast<std::int64_t>(duration*1000);
        if(SUCCEEDED(player_->GetVolume(&volume)) && std::isfinite(volume) && volume>=0 && volume<=1){sample.volume=static_cast<int>(volume*1000);sample.volume_max=1000;}
        float speed=1,tempo=1;if(messages_){messages_->Send(AIMP_MSG_PROPERTY_SPEED,AIMP_MSG_PROPVALUE_GET,&speed);messages_->Send(AIMP_MSG_PROPERTY_TEMPO,AIMP_MSG_PROPVALUE_GET,&tempo);}
        sample.speed=static_cast<double>(speed)*tempo;
        Ref<IAIMPFileInfo> info;if(SUCCEEDED(player_->GetInfo(info.put())) && info){sample.title=utf8(wide(string_property(info.get(),AIMP_FILEINFO_PROPID_TITLE).get()));sample.artist=utf8(wide(string_property(info.get(),AIMP_FILEINFO_PROPID_ARTIST).get()));}
        if(sample.title.empty())sample.title=std::filesystem::u8path(key).stem().u8string();
        if(restarted) ++cooldown_session_;
        sample.key=key;sample.session=key+std::to_string(cooldown_session_);sample.restarted=restarted;cooldown_observer_.observe(sample,{},true);
        sample.manual_switch=restarted && !manual_backward_ && GetTickCount64()<=manual_switch_until_;
        sample.restarted=restarted;sample.replay=selected_replay_ || (restarted && manual_backward_);sample.automatic=selected_automatic_ && !sample.manual_switch;statistics_.observe(sample,key);
    }
    StatisticsWindowData statistics_data() {
        std::lock_guard<std::recursive_mutex> lock(mutex_);statistics_.poll();StatisticsWindowData data;
        data.records=statistics_.records();data.options=statistics_.options;data.collecting=statistics_.collecting;data.status=statistics_.status;data.logs=log_.tail();data.finite=weighted_active() && cycle_mode();
        data.sum_device_rolls=sum_device_rolls_;
        auto playlist=playlist_for(current_track().get());
        if(playlist)for(int i=0;i<playlist->GetItemCount();++i){Ref<IAIMPPlaylistItem> item;if(SUCCEEDED(playlist->GetItem(i,IID_IAIMPPlaylistItem,item.out())) && item){const auto key=track_key(item.get());data.library.insert(statistics_.identity(key));if(selection_weight(effective_weight(key).weight)>0 && (!active_pass_ || !active_pass_->played.count(key)))++data.pass_remaining;}}
        if(active_pass_)data.pass_heard=active_pass_->played.size();return data;
    }
    void show_statistics(int page=0) {
        statistics_window_.on_roll_scope=[this](bool sum){std::lock_guard<std::recursive_mutex> lock(mutex_);sum_device_rolls_=sum;save_preferences();update_monitor();};
        statistics_window_.on_feedback=[this](const std::wstring& message){settings_window_.feedback(message);};
        statistics_window_.on_log_folder=[this]{if(!log_file_.empty() && reinterpret_cast<INT_PTR>(ShellExecuteW(statistics_window_.handle(),L"open",log_file_.parent_path().c_str(),nullptr,nullptr,SW_SHOWNORMAL))<=32)throw std::runtime_error("Could not open log folder");};
        statistics_window_.on_data=[this]{return statistics_data();};
        statistics_window_.on_settings=[this](const ignorant::LearningOptions& options,bool collecting){std::lock_guard<std::recursive_mutex> lock(mutex_);statistics_.options=options;statistics_.options_changed();seed_adjustments();statistics_.pause(!collecting);save_preferences();changed();refresh_cooldown_preview();update_monitor();};
        statistics_window_.on_clear=[this]{std::lock_guard<std::recursive_mutex> lock(mutex_);statistics_.clear();changed();};
        statistics_window_.on_sync=[this]{std::lock_guard<std::recursive_mutex> lock(mutex_);statistics_.poll(true);};
        statistics_window_.on_export=[this](bool csv){
            wchar_t filename[MAX_PATH]=L"IgnorantShuffle-statistics";OPENFILENAMEW save{sizeof(save)};save.hwndOwner=statistics_window_.handle();save.lpstrFile=filename;save.nMaxFile=MAX_PATH;save.lpstrFilter=csv?L"CSV files (*.csv)\0*.csv\0\0":L"JSON files (*.json)\0*.json\0\0";save.lpstrDefExt=csv?L"csv":L"json";save.Flags=OFN_OVERWRITEPROMPT|OFN_PATHMUSTEXIST;
            if(!GetSaveFileNameW(&save))return;const auto records=statistics_data().records;std::ofstream output(std::filesystem::path(filename),std::ios::binary);output<<(csv?ignorant::statistics_csv(records):ignorant::statistics_json(records));output.close();if(!output)throw std::runtime_error("Could not export statistics");
        };
        statistics_window_.show(module,settings_window_.handle(),page,true);
    }
    void open_monitor(bool activate = false) {
        if (shutting_down_) return;
        if (!monitor_.handle()) {
            monitor_.on_tick = [this] { std::lock_guard<std::recursive_mutex> lock(mutex_);flush_queue_refresh(); statistics_tick(); update_tick();
                if (GetTickCount64() >= next_shared_poll_) {
                    next_shared_poll_ = GetTickCount64() + 5000;
                    check_shared_settings();
                }
                update_monitor(); };
            monitor_.on_statistics = [this] { show_settings(3); };
            monitor_.on_updates = [this] { show_updates(); };
            monitor_.on_enabled = [this](bool enabled) { set_enabled(enabled); };
            monitor_.on_pinned = [this](bool pinned) { pinned_ = pinned; save_preferences(); update_monitor(); };
            monitor_.on_attached = [this](bool attached) {
                side_panel_ = attached;
                log_.write("monitor.attach", "enabled=" + std::to_string(attached));
                update_monitor(); save_preferences();
            };
            monitor_.on_weights = [this] { Show(monitor_.handle()); };
            monitor_.on_move = [this] { save_preferences(); };
            monitor_.on_logs = [this] {show_settings(5);};
            monitor_.on_error = [this](const std::string& error) { log_.write("monitor.error", error); };
            monitor_.on_reroll = [this] { reroll_next(); };
            monitor_.on_weight = [this](int weight) { apply_current_weight(weight); };
            monitor_.on_cooldown = [this](int tracks) { set_cooldown(tracks); };
            monitor_.on_finite = [this](bool enabled) { set_finite(enabled); };
            if (!monitor_.create(module)) throw std::runtime_error("Could not create the IgnorantShuffle floating window.");
            if (!preferences_file_.empty()) {
                RECT bounds{}; GetWindowRect(monitor_.handle(), &bounds);
                const auto width = static_cast<int>(GetPrivateProfileIntW(L"Monitor", L"Width", bounds.right - bounds.left, preferences_file_.c_str()));
                const auto height = static_cast<int>(GetPrivateProfileIntW(L"Monitor", L"Height", bounds.bottom - bounds.top, preferences_file_.c_str()));
                monitor_.restore_size(width, height);
                const auto x = static_cast<int>(GetPrivateProfileIntW(L"Monitor", L"X", 80, preferences_file_.c_str()));
                const auto y = static_cast<int>(GetPrivateProfileIntW(L"Monitor", L"Y", 80, preferences_file_.c_str()));
                monitor_.restore_position(x, y);
            }
        }
        update_monitor();
        monitor_.show(activate);
    }

    bool repeat_track() {
        BOOL repeat = FALSE;
        return messages_ && SUCCEEDED(messages_->Send(AIMP_MSG_PROPERTY_REPEAT, AIMP_MSG_PROPVALUE_GET, &repeat)) && repeat;
    }

    bool repeat_playlist() const {
        int action = 2;
        return messages_ && SUCCEEDED(messages_->Send(AIMP_MSG_PROPERTY_ACTION_ON_END_OF_PLAYLIST, AIMP_MSG_PROPVALUE_GET, &action)) && action == 1;
    }

    bool weighted_active() { return enabled_ && shuffle_enabled() && !repeat_track(); }
    bool cycle_mode() const { return finite_ || repeat_playlist(); }

    bool shuffle_enabled() {
        BOOL enabled = FALSE;
        return messages_ && SUCCEEDED(messages_->Send(AIMP_MSG_PROPERTY_SHUFFLE, AIMP_MSG_PROPVALUE_GET, &enabled)) && enabled;
    }
    Ref<IAIMPPlaylist> playlist_for(IUnknown* current) {
        const auto occurrence = occurrence_from(current);
        if (occurrence) current = occurrence->item.get();
        auto playlist = query<IAIMPPlaylist>(current, IID_IAIMPPlaylist);
        if (playlist) return playlist;
        auto item = query<IAIMPPlaylistItem>(current, IID_IAIMPPlaylistItem);
        if (!item) {
            auto entry = query<IAIMPPlaybackQueueItem>(current, IID_IAIMPPlaybackQueueItem);
            if (entry) entry->GetValueAsObject(AIMP_PLAYBACKQUEUEITEM_PROPID_PLAYLISTITEM, IID_IAIMPPlaylistItem, item.out());
        }
        // The official SDK exposes the item's owning playlist directly.
        if (item) {
            item->GetValueAsObject(AIMP_PLAYLISTITEM_PROPID_PLAYLIST, IID_IAIMPPlaylist, playlist.out());
            if (playlist) {
                int index = -1;
                item->GetValueAsInt32(AIMP_PLAYLISTITEM_PROPID_INDEX, &index);
                Ref<IAIMPPlaylistItem> member;
                if (index >= 0 && SUCCEEDED(playlist->GetItem(index, IID_IAIMPPlaylistItem, member.out())) && same_object(member.get(), item.get()))
                    return playlist;
            }
            return {}; // Removed source item: do not switch to an unrelated playlist.
        }
        playlists_->GetPlayingPlaylist(playlist.put());
        if (!playlist) playlists_->GetActivePlaylist(playlist.put());
        return playlist;
    }
    std::shared_ptr<Occurrence> source_for(IUnknown* current, LongWord flags, const Ref<IAIMPPlaylist>& playlist) {
        Ref<IAIMPPlaylistItem> item;
        if (flags == AIMP_PLAYBACKQUEUE_FLAGS_START_FROM_ITEM)
            item = query<IAIMPPlaylistItem>(current, IID_IAIMPPlaylistItem);
        else if (flags == AIMP_PLAYBACKQUEUE_FLAGS_START_FROM_CURSOR) {
            auto properties = query<IAIMPPropertyList>(playlist.get(), IID_IAIMPPropertyList);
            int cursor = -1;
            if (properties) properties->GetValueAsInt32(AIMP_PLAYLIST_PROPID_PLAYBACKCURSOR, &cursor);
            // PlaybackCursor indexes AIMP's internal queue, not the visible
            // playlist. See SDK PlaylistManagerTerms: match PlaybackQueueIndex.
            if (cursor >= 0) {
                for (int index = 0; index < playlist->GetItemCount(); ++index) {
                    Ref<IAIMPPlaylistItem> candidate;
                    if (FAILED(playlist->GetItem(index, IID_IAIMPPlaylistItem, candidate.out())) || !candidate) continue;
                    int queue_index = -1;
                    if (SUCCEEDED(candidate->GetValueAsInt32(AIMP_PLAYLISTITEM_PROPID_PLAYBACKQUEUEINDEX, &queue_index)) && queue_index == cursor) {
                        item = std::move(candidate);
                        break;
                    }
                }
            }
            int row = -1;
            if (item) item->GetValueAsInt32(AIMP_PLAYLISTITEM_PROPID_INDEX, &row);
            log_.write("queue.cursor.resolve", "cursor=" + std::to_string(cursor) + " playlist_row=" + std::to_string(row) + ' ' + describe_item(item.get()));
        }
        if (!item) {
            if (!beginning_ || !same_object(beginning_->playlist.get(), playlist.get()))
                beginning_ = remember({}, playlist);
            return beginning_;
        }
        if (flags == AIMP_PLAYBACKQUEUE_FLAGS_START_FROM_CURSOR && awaiting_stream_start_ && audible_ && same_object(audible_->item.get(), item.get())) return audible_;
        if (playing_ && same_object(playing_->item.get(), item.get())) return playing_;
        if (flags == AIMP_PLAYBACKQUEUE_FLAGS_START_FROM_CURSOR && audible_ && same_object(audible_->item.get(), item.get())) return audible_;
        // A reroll/weight edit can leave abandoned unplayed nodes in history.
        // Prefer the live plan over those older nodes when AIMP probes ahead.
        for (const auto& root : {cursor_source_, playing_, beginning_}) {
            auto pending = root ? root->next.lock() : nullptr;
            for (int depth = 0; pending && !pending->started && depth < 256; ++depth) {
                if (same_object(pending->item.get(), item.get())) return pending;
                pending = pending->next.lock();
            }
        }
        for (auto it = history_.begin(); it != history_.end(); ++it)
            // A lookahead request must not resume a cached successor belonging
            // to a past playback of this same playlist item.
            if (!(*it)->started && same_object((*it)->item.get(), item.get())) return *it;
        return remember(std::move(item), playlist);
    }
    void changed(bool preserve_current = false, bool notify_host = true) {
        std::vector<std::shared_ptr<Occurrence>> retained;
        if (preserve_current && playing_) {
            retained.push_back(playing_);
            auto next = playing_->next.lock();
            while (next && !next->started && retained.size() <= 256) {
                retained.push_back(next);
                next = next->next.lock();
            }
        }
        log_.write("queue.invalidate", "playing=" + context_id(playing_) + " contexts=" + std::to_string(history_.size()) + " retained=" + std::to_string(retained.size()));
        for (auto& occurrence : history_) {
            if (std::find(retained.begin(), retained.end(), occurrence) != retained.end()) continue;
            occurrence->next.reset(); occurrence->decision_ready = false;
        }
        if (notify_host && queue_) queue_->NotifyChanged(static_cast<IAIMPExtensionPlaybackQueue*>(this));
        request_monitor_update();
    }
    HRESULT publish(const std::shared_ptr<Occurrence>& occurrence, IAIMPPlaybackQueueItem* output, bool history_navigation = false) {
        Ref<IUnknown> token;
        *token.put() = new QueueToken(occurrence, history_navigation);
        auto result = output->SetValueAsObject(AIMP_PLAYBACKQUEUEITEM_PROPID_PLAYLISTITEM, occurrence->item.get());
        if (FAILED(result)) { log_.write("queue.publish.error", "item result=" + std::to_string(result)); return result; }
        result = output->SetValueAsObject(AIMP_PLAYBACKQUEUEITEM_PROPID_CUSTOM, token.get());
        if (FAILED(result)) log_.write("queue.publish.error", "custom result=" + std::to_string(result));
        return result;
    }
    // apiPlayer.h says HRESULT, but the Delphi definition and help specify LongBool:
    // 0 disables our queue; any nonzero result handles it, including an empty queue.
    HRESULT handled(const std::shared_ptr<Occurrence>& occurrence, IAIMPPlaybackQueueItem* output, bool history_navigation = false) {
        if (!occurrence || FAILED(publish(occurrence, output, history_navigation))) {
            output->SetValueAsObject(AIMP_PLAYBACKQUEUEITEM_PROPID_PLAYLISTITEM, nullptr);
            output->SetValueAsObject(AIMP_PLAYBACKQUEUEITEM_PROPID_CUSTOM, nullptr);
        }
        return TRUE;
    }
    std::shared_ptr<Occurrence> remember(Ref<IAIMPPlaylistItem> item, Ref<IAIMPPlaylist> playlist) {
        auto result = std::make_shared<Occurrence>();
        result->id = next_occurrence_id_++;
        result->item = std::move(item);
        result->playlist = std::move(playlist);
        history_.push_back(result);
        if (history_.size() > 256) history_.pop_front();
        return result;
    }
    std::shared_ptr<Occurrence> finite_end(const std::shared_ptr<Occurrence>& source, const Ref<IAIMPPlaylist>& playlist,
        const Ref<IAIMPPlaylistItem>& avoid, bool reroll) {
        const int action = !finite_ && repeat_playlist() ? 1 : 2;
        source->pass_end = true;
        Ref<IAIMPPlaylist> target;
        if (action == 1 && source->finite_pool.positive) target = playlist;
        const auto cached = source->next.lock();
        if (!reroll && target && cached && source->end_action == action && cached->pass && cached->pass != source->pass &&
            same_object(cached->playlist.get(), target.get()) && playlist_for(cached->item.get()) &&
            effective_weight(track_key(cached->item.get())).weight >= minimum_weight_) {
            source->decision = cached->incoming_decision; return cached;
        }
        source->end_action = action; source->next.reset();
        log_.write("shuffle.finite.end", "source=" + context_id(source) + " action=" + std::to_string(action) + " target=" + std::to_string(static_cast<bool>(target)));
        if (!target) return {};
        auto root = remember({}, target); root->pass = new_pass(target);
        auto next = choose_next(root, target, avoid, reroll, false);
        if (next) {
            next->previous = source; source->next = next; source->decision = root->decision;
        }
        return next;
    }
    std::shared_ptr<Occurrence> choose_next(const std::shared_ptr<Occurrence>& source, const Ref<IAIMPPlaylist>& playlist,
        const Ref<IAIMPPlaylistItem>& avoid = {}, bool reroll = false, bool follow_end = true) {
        std::vector<Ref<IAIMPPlaylistItem>> items;
        std::vector<double> probabilities;
        std::vector<std::string> keys;
        for (int i = 0; i < playlist->GetItemCount(); ++i) {
            Ref<IAIMPPlaylistItem> item;
            if (FAILED(playlist->GetItem(i, IID_IAIMPPlaylistItem, item.out())) || !item) continue;
            // AIMP checks PLAYINGSWITCH itself; SDK forbids filtering it here.
            const auto key = track_key(item.get());
            if (key.empty()) continue;
            items.push_back(std::move(item));
            keys.push_back(key);
        }
        const auto mean=statistics_.mean(keys);
        for (const auto& key : keys) probabilities.push_back(learned_weight(key,mean));
        ignorant::CooldownPool pool;
        if (cycle_mode()) {
            ensure_pass(source, playlist);
            // A delayed cursor probe can still refer to the preceding audible
            // source after its successor committed. Preserve that known answer.
            const auto committed_next = source->next.lock();
            if (!reroll && source->decision_ready && committed_next && committed_next->started && committed_next->pass == source->pass) {
                for (std::size_t i = 0; i < items.size(); ++i)
                    if (probabilities[i] > 0 && same_object(items[i].get(), committed_next->item.get())) return committed_next;
            }
            source->finite_pool = ignorant::finite_pool(keys, probabilities, projected_pass(source));
            pool.indices = source->finite_pool.indices; pool.distinct_positive = source->finite_pool.positive;
        } else pool = ignorant::cooldown_pool(keys, probabilities, projected_recent(source), cooldown_);
        source->pass_end = false;
        const bool same_pool = source->cooldown.indices == pool.indices;
        cooldown_preview_ = pool;
        cooldown_preview_ready_ = true;
        source->cooldown = std::move(pool);
        // Compact in place; the retained zero entries explain exclusions in UI.
        std::size_t kept = 0;
        for (const auto index : source->cooldown.indices) {
            if (kept != index) { items[kept] = std::move(items[index]); keys[kept] = std::move(keys[index]); probabilities[kept] = probabilities[index]; }
            ++kept;
        }
        items.resize(kept); keys.resize(kept); probabilities.resize(kept);
        if (avoid) {
            const auto old_key = track_key(avoid.get());
            bool alternative = false;
            for (std::size_t i = 0; i < items.size(); ++i) if (probabilities[i] > 0 && keys[i] != old_key) alternative = true;
            if (alternative) {
                for (std::size_t i = items.size(); i-- > 0;) {
                    if (keys[i] != old_key) continue;
                    items.erase(items.begin() + i); keys.erase(keys.begin() + i); probabilities.erase(probabilities.begin() + i);
                }
            }
        }
        auto cached = source->next.lock();
        if (cached && !reroll && same_pool) {
            for (std::size_t index = 0; index < items.size(); ++index) {
                if (probabilities[index] > 0 && same_object(items[index].get(), cached->item.get())) {
                    log_.write("queue.next.cached", "source=" + context_id(source) + " next=" + context_id(cached));
                    return cached;
                }
            }
        }
        const auto unit = cycle_mode() && source->finite_pool.positive == source->finite_pool.played ? 0.0 : std::generate_canonical<double, 53>(random_);
        const auto decision = ignorant::choose_details(probabilities, unit);
        source->decision = decision;
        source->decision_ready = true;
        source->rerolled = reroll;
        request_monitor_update();
        if (!decision.index) {
            if (cycle_mode() && follow_end) return finite_end(source, playlist, avoid, reroll);
            log_.write("queue.next.stop", "source=" + context_id(source) + " reason=no_positive_weights excluded=" + std::to_string(decision.excluded));
            source->next.reset(); return {};
        }
        auto next = remember(items[*decision.index], playlist);
        next->pass = cycle_mode() ? source->pass : nullptr;
        if (cycle_mode()) {
            next->pass_path = source->pass_path;
            if (next->pass_path->size() != source->pass_position)
                next->pass_path = std::make_shared<std::vector<std::string>>(source->pass_path->begin(), source->pass_path->begin() + source->pass_position);
            next->pass_path->push_back(keys[*decision.index]);
            next->pass_position = source->pass_position + 1;
        }
        next->incoming_decision = decision;next->incoming_fallback=source->cooldown.fallback;
        next->planned = true;
        source->next = next; next->previous = source;
        std::ostringstream details;
        details << std::setprecision(17) << "source=" << source->id << " next=" << next->id << " weight=" << decision.weight << " probability=" << decision.probability
            << " roll=" << decision.draw << " interval=[" << decision.lower << ',' << decision.upper << ") eligible=" << decision.eligible << " excluded=" << decision.excluded
            << " reroll=" << reroll << " cooldown=" << cooldown_ << " cooling=" << source->cooldown.blocked
            << " cooldown_capacity=" << source->cooldown.distinct_positive << " cooldown_fallback=" << source->cooldown.fallback << ' ' << describe_item(next->item.get());
        log_.write("queue.next.draw", details.str());
        return next;
    }
    void count_next_roll(const std::shared_ptr<Occurrence>& source) {
        // AIMP also requests the successor of its queued next track. Count that
        // choice when its source starts, so prefetch cannot inflate a reroll.
        if (!source || (source->planned && !source->started)) return;
        auto next = source->next.lock();
        if (!next || next->roll_counted) return;
        next->roll_counted = true;
        ++session_rolls_;
        statistics_.counter("roll");
    }
    std::vector<int> selected_rows(HWND window) const {
        (void)window;
        auto rows = track_table_.selected();
        rows.erase(std::remove_if(rows.begin(), rows.end(), [this](int row) { return row < 0 || static_cast<std::size_t>(row) >= visible_tracks_.size(); }), rows.end());
        return rows;
    }
    std::vector<std::string> selected_tracks(HWND window) const {
        std::vector<std::string> tracks;
        for (const auto row : selected_rows(window)) tracks.push_back(visible_tracks_[row]);
        return tracks;
    }
    static double parse_custom_weight(const std::wstring& text) {
        std::istringstream input(utf8(text)); input.imbue(std::locale::classic());
        double value;
        if (!(input >> value) || !(input >> std::ws).eof() || !std::isfinite(value) || value < 0)
            throw std::runtime_error("Enter a finite, nonnegative weight, for example 2.5 or 25. Zero excludes selected tracks.");
        return value;
    }
    static std::wstring weight_text(double value) {
        std::wostringstream text; text.imbue(std::locale::classic());
        text << std::setprecision(std::numeric_limits<double>::max_digits10) << value;
        return text.str();
    }
    static std::wstring display_weight(double value) {
        if(std::abs(value)<1e12)value=std::trunc(value*100+std::copysign(1e-9,value))/100;
        std::wostringstream out;out.imbue(std::locale::classic());out<<std::fixed<<std::setprecision(2)<<(std::abs(value)<.01?0:value);
        auto text=out.str();while(!text.empty() && text.back()==L'0')text.pop_back();if(!text.empty() && text.back()==L'.')text.pop_back();return text;
    }
    std::wstring weight_summary(const std::string& key) {
        const auto base=effective_weight(key).weight;
        const auto points=(statistics_.options.smart || statistics_.options.persist)?base*smart_score(key):0;
        return display_weight(base)+(points<0?L" - ":L" + ")+display_weight(std::abs(points));
    }
    void save_adjustment_points(const std::vector<std::string>& keys,double points) {
        std::map<std::string,double> values;
        for(const auto& key:keys) {
            const auto base=effective_weight(key).weight;
            if(!std::isfinite(points) || std::abs(points)>base*statistics_.options.limit+1e-9 || (base==0 && points!=0))throw std::runtime_error("Adjustment exceeds this track's smart limit in weight points.");
            values[key]=base==0?1:1+std::clamp(points/base,-statistics_.options.limit,statistics_.options.limit);
        }
        adjustment_storage_.set_values(values);statistics_.options.persist=true;save_preferences();changed();refresh_cooldown_preview();
    }
    double smart_score(const std::string& key) {
        if(statistics_.options.persist) {
            ignorant::Weights defaults;defaults.set_default(1);
            const auto saved=adjustment_storage_.resolve(defaults,key);
            if(!saved.file.empty())return std::clamp(saved.weight-1,-statistics_.options.limit,statistics_.options.limit);
        }
        return statistics_.score(key);
    }
    void seed_adjustments() {
        if(!statistics_.options.persist)return;
        ignorant::Weights neutral;neutral.set_default(1);std::map<std::string,double> initial;
        for(const auto& r:statistics_.records()) {
            if(r.kind=="F" && adjustment_storage_.target(r.key) && adjustment_storage_.resolve(neutral,r.key).file.empty())
                initial[r.key]=1+statistics_.score(r.key);
        }
        adjustment_storage_.set_values(initial,true);
    }
    void save_adjustment(const std::vector<std::string>& keys,double percent) {
        if(!std::isfinite(percent) || std::abs(percent)>statistics_.options.limit*100+1e-9)throw std::runtime_error("Smart adjustment exceeds the configured maximum percent.");
        adjustment_storage_.set_many(keys,1+percent/100);
        statistics_.options.persist=true;save_preferences();changed();refresh_cooldown_preview();
    }
    double learned_weight(const std::string& key,double mean) {
        const auto& o=statistics_.options;
        return ignorant::learning_weight(effective_weight(key).weight,minimum_weight_,statistics_.plays(key),mean,o.balance,o.balance_strength,o.smart || o.persist,smart_score(key),o.limit);
    }
    double selection_weight(double weight) const { return weight >= minimum_weight_ ? weight : 0.0; }
    static double parse_minimum_weight(const std::wstring& text) {
        std::istringstream input(utf8(text)); input.imbue(std::locale::classic());
        double value;
        if (!(input >> value) || !(input >> std::ws).eof() || !std::isfinite(value) || value <= 0)
            throw std::runtime_error("Minimum weight must be finite and greater than 0, for example 0.1 or 1.");
        return value;
    }
    void apply_minimum_weight(HWND window) {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        minimum_weight_ = parse_minimum_weight(control_text(window, IDC_MINIMUM_WEIGHT));
        save_preferences(); changed(); refresh_cooldown_preview();
        if (dialog_) refresh(dialog_);
        update_monitor();
        log_.write("weights.minimum", "weight=" + utf8(weight_text(minimum_weight_)));
        storage_status(window, L"Minimum eligible weight applied: " + weight_text(minimum_weight_) + L". Stored track weights kept."
            + (preferences_error_.empty() ? L"" : L"\r\n" + preferences_error_));
    }
    void apply_default_weight(HWND window) {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        weights_.set_default(parse_custom_weight(control_text(window, IDC_DEFAULT_WEIGHT)));
        save_preferences(); changed(); refresh_cooldown_preview();
        if (dialog_) refresh(dialog_);
        update_monitor();
        log_.write("weights.default", "weight=" + utf8(weight_text(weights_.fallback())));
        storage_status(window, L"Default weight applied: " + weight_text(weights_.fallback()) + L". Explicit track weights kept."
            + (preferences_error_.empty() ? L"" : L"\r\n" + preferences_error_));
    }
    void apply_editor_weight(HWND window, double value) {
        if (!std::isfinite(value) || value < 0) throw std::runtime_error("Weight must be finite and nonnegative.");
        const auto tracks = selected_tracks(window);
        if (tracks.empty()) throw std::runtime_error("Select one or more tracks first.");
        try { storage_.set_many(tracks, value); }
        catch (...) { changed(); refresh_cooldown_preview(); update_monitor(); refresh(window); throw; }
        changed(); refresh_cooldown_preview(); update_monitor(); refresh(window);
        std::wostringstream status;
        status << L"Saved weight " << std::setprecision(8) << value << L" to " << tracks.size() << L" selected entries in their music roots";
        if(GetFocus()!=GetDlgItem(window,IDC_ADJUSTMENT)) {
            const auto score=smart_score(tracks.front())*effective_weight(tracks.front()).weight;bool same=true;
            for(const auto& key:tracks)if(smart_score(key)*effective_weight(key).weight!=score)same=false;
            SetDlgItemTextW(window,IDC_ADJUSTMENT,same?display_weight(score).c_str():L"");
        }
        SetDlgItemTextW(window, IDC_STATUS, status.str().c_str());
        std::ostringstream details;
        details << std::setprecision(17) << "count=" << tracks.size() << " weight=" << value << " storage=music-roots";
        log_.write("weights.bulk", details.str());
    }
    static LRESULT CALLBACK list_proc(HWND list, UINT message, WPARAM wparam, LPARAM lparam, UINT_PTR id, DWORD_PTR) {
        if (message == WM_KEYDOWN && wparam == 'A' && GetKeyState(VK_CONTROL) < 0) {
            SendMessageW(GetParent(list), WM_COMMAND, MAKEWPARAM(IDC_SELECT_ALL, BN_CLICKED), 0); return 0;
        }
        if (message == WM_CHAR && wparam == 1) return 0;
        if (message == WM_NCDESTROY) RemoveWindowSubclass(list, list_proc, id);
        return DefSubclassProc(list, message, wparam, lparam);
    }
    void refresh(HWND window) {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        const auto old_rows = selected_rows(window);
        const auto old_tracks = visible_tracks_;
        const auto list = GetDlgItem(window, IDC_TRACKS);
        const auto top = ListView_GetTopIndex(list);
        const auto caret = ListView_GetNextItem(list, -1, LVNI_FOCUSED);
        const auto anchor = ListView_GetSelectionMark(list);
        Ref<IAIMPPlaylist> playlist;
        if (playlists_) playlists_->GetActivePlaylist(playlist.put());
        const bool preserve = same_object(editor_playlist_.get(), playlist.get());
        std::vector<std::string> tracks;
        std::vector<TrackTableRow> rows;
        std::map<std::wstring, std::vector<std::pair<std::size_t, int>>> labels;
        if (playlist) {
            for (int i = 0; i < playlist->GetItemCount(); ++i) {
                Ref<IAIMPPlaylistItem> item;
                if (FAILED(playlist->GetItem(i, IID_IAIMPPlaylistItem, item.out())) || !item) continue;
                const auto key = track_key(item.get());
                if (key.empty()) continue;
                tracks.push_back(key);
                auto label = track_label(item.get());
                const auto path = from_utf8(key);
                if (label == path && key.find("://") == std::string::npos) label = std::filesystem::path(path).filename().wstring();
                labels[label].emplace_back(rows.size(), i);
                rows.push_back({std::move(label), path, {}, 0, 0});
            }
        }
        for (const auto& group : labels) {
            if (group.second.size() < 2) continue;
            for (const auto& [index, position] : group.second) {
                auto& row = rows[index];
                Ref<IAIMPPlaylistItem> item;
                if (SUCCEEDED(playlist->GetItem(position, IID_IAIMPPlaylistItem, item.out())) && item) {
                    auto info = item_info(item.get());
                    INT64 bytes = 0;
                    if (info && SUCCEEDED(info->GetValueAsInt64(AIMP_FILEINFO_PROPID_FILESIZE, &bytes)) && bytes > 0)
                        row.title += L"  [" + std::to_wstring(bytes) + L" bytes]";
                }
                row.title += L"  " + row.path;
            }
        }
        for (std::size_t i = 0; i < tracks.size(); ++i) {
            const auto value = effective_weight(tracks[i]);
            rows[i].source = value.file.empty() ? L"Default" : L"Music root";
            rows[i].weight = value.weight;
            rows[i].below_minimum = value.weight < minimum_weight_;
            rows[i].editing_weight = smart_score(tracks[i])*value.weight;
            rows[i].weight_detail = weight_summary(tracks[i]);
        }
        track_table_.sort(rows);
        tracks.clear();
        for (const auto& row : rows) tracks.push_back(utf8(row.path));
        std::vector<int> selected;
        std::vector<int> remapped(old_tracks.size(), -1);
        if (preserve) {
            std::map<std::string, std::deque<int>> positions;
            for (std::size_t row = 0; row < tracks.size(); ++row) positions[tracks[row]].push_back(static_cast<int>(row));
            for (std::size_t old = 0; old < old_tracks.size(); ++old) {
                auto& available = positions[old_tracks[old]];
                if (!available.empty()) { remapped[old] = available.front(); available.pop_front(); }
            }
            for (const auto old : old_rows) if (remapped[old] >= 0) selected.push_back(remapped[old]);
        }
        const auto remap = [&](int old) { return old >= 0 && static_cast<std::size_t>(old) < remapped.size() ? remapped[old] : -1; };
        editor_playlist_ = playlist;
        visible_tracks_ = std::move(tracks);
        track_table_.replace(std::move(rows), selected, remap(caret), remap(anchor), std::max(0, remap(top)),
            true, L"Smart adjustment (points)");
        editor_selection_pending_ = false;
        selection(window);
    }
    void selection(HWND window) {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        const auto tracks = selected_tracks(window);
        for (int value = 0; value <= 10; ++value) EnableWindow(GetDlgItem(window, IDC_EDITOR_WEIGHT_0 + value), !tracks.empty());
        EnableWindow(GetDlgItem(window, IDC_APPLY_WEIGHT), !tracks.empty());
        EnableWindow(GetDlgItem(window, IDC_SELECT_ALL), !visible_tracks_.empty());
        EnableWindow(GetDlgItem(window, IDC_RESET_WEIGHT), FALSE);
        for(int id:{IDC_ADJUSTMENT,IDC_APPLY_ADJUSTMENT,IDC_RESET_ADJUSTMENT})EnableWindow(GetDlgItem(window,id),!tracks.empty());
        if (tracks.empty()) {
            SetDlgItemTextW(window, IDC_STATUS, L"No tracks selected. Use Ctrl/Shift-click or Select all, then click a weight."); return;
        }
        const double weight = effective_weight(tracks.front()).weight;
        bool mixed = false, can_reset = true;
        for (const auto& track : tracks) {
            mixed = mixed || effective_weight(track).weight != weight;
            can_reset = can_reset && storage_.target(track).has_value();
        }
        for (int value = 0; value <= 10; ++value) EnableWindow(GetDlgItem(window, IDC_EDITOR_WEIGHT_0 + value), can_reset);
        EnableWindow(GetDlgItem(window, IDC_APPLY_WEIGHT), can_reset);
        std::wostringstream status;
        if (!can_reset) status << L"Add every selected track's music root in Weight storage. ";
        status << tracks.size() << L" selected | Weight: ";
        if (mixed) status << L"mixed"; else status << std::setprecision(8) << weight;
        if (GetFocus() != GetDlgItem(window, IDC_WEIGHT)) {
            std::wostringstream custom;
            if (!mixed) custom << std::setprecision(std::numeric_limits<double>::max_digits10) << weight;
            SetDlgItemTextW(window, IDC_WEIGHT, custom.str().c_str());
        }
        if(GetFocus()!=GetDlgItem(window,IDC_ADJUSTMENT)) {
            const auto score=smart_score(tracks.front())*effective_weight(tracks.front()).weight;bool same=true;
            for(const auto& key:tracks)if(smart_score(key)*effective_weight(key).weight!=score)same=false;
            SetDlgItemTextW(window,IDC_ADJUSTMENT,same?display_weight(score).c_str():L"");
        }
        SetDlgItemTextW(window, IDC_STATUS, status.str().c_str());
        EnableWindow(GetDlgItem(window, IDC_RESET_WEIGHT), can_reset);
    }
    static std::wstring control_text(HWND window, int id) {
        const auto child = GetDlgItem(window, id);
        std::vector<wchar_t> text(GetWindowTextLengthW(child) + 1);
        GetWindowTextW(child, text.data(), static_cast<int>(text.size()));
        return text.data();
    }
    void fill_transfer_roots(HWND window) {
        SendDlgItemMessageW(window, IDC_TRANSFER_ROOT, CB_RESETCONTENT, 0, 0);
        for (const auto& root : music_folders_)
            SendDlgItemMessageW(window, IDC_TRANSFER_ROOT, CB_ADDSTRING, 0, reinterpret_cast<LPARAM>(root.c_str()));
        if (!music_folders_.empty()) SendDlgItemMessageW(window, IDC_TRANSFER_ROOT, CB_SETCURSEL, 0, 0);
        for (const auto id : {IDC_IMPORT, IDC_EXPORT}) EnableWindow(GetDlgItem(window, id), !music_folders_.empty());
    }
    void transfer_file(const std::filesystem::path& path, bool save, const std::filesystem::path& root) {
        storage_.transfer(root, path, save);
        if (!save) { storage_error_.clear(); changed(); refresh_cooldown_preview(); update_monitor(); if (dialog_) refresh(dialog_); }
    }
    void storage_transfer(HWND window, bool save) {
        const auto index = SendDlgItemMessageW(window, IDC_TRANSFER_ROOT, CB_GETCURSEL, 0, 0);
        if (index < 0 || static_cast<std::size_t>(index) >= music_folders_.size()) throw std::runtime_error("Select a music root for import/export.");
        const auto root = music_folders_[index];
        const auto path = choose_file(window, save);
        if (path.empty()) return;
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        transfer_file(path, save, root);
        storage_status(window, (save ? L"Copied weights file from " : L"Replaced weights file in ") + root.wstring());
    }
    void storage_status(HWND window, const std::wstring& prefix = L"") {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        std::wstring status = prefix;
        if (!status.empty()) status += L"\r\n";
        if (!storage_error_.empty()) status += L"Error: " + storage_error_ + L"\r\n";
        if (music_folders_.empty()) status += L"Add music roots before saving track weights. Unconfigured tracks use the default weight.";
        for (const auto& root : music_folders_) status += (root / L"IgnorantShuffle.weights.tsv").wstring() + L"\r\n";
        SetDlgItemTextW(window, IDC_STORAGE_STATUS, status.c_str());
    }
    void apply_storage_dialog(HWND window) {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        set_storage(parse_roots(control_text(window, IDC_MUSIC_FOLDER)));
        if (dialog_) refresh(dialog_);
        fill_transfer_roots(window);
        storage_status(window, L"Music roots applied; weights reloaded.");
    }
    void browse_music_folder(HWND window) {
        const auto initialized = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
        struct ComGuard { HRESULT result; ~ComGuard() { if (SUCCEEDED(result)) CoUninitialize(); } } guard{initialized};
        Ref<IFileDialog> browser;
        if (FAILED(CoCreateInstance(CLSID_FileOpenDialog, nullptr, CLSCTX_INPROC_SERVER, IID_IFileDialog, browser.out())))
            throw std::runtime_error("Could not open the music-folder chooser. Enter its full path instead.");
        browser->SetOptions(FOS_PICKFOLDERS | FOS_PATHMUSTEXIST | FOS_FORCEFILESYSTEM | FOS_DONTADDTORECENT);
        browser->SetTitle(L"Choose your main music folder (for example, D:\\Music)");
        if (FAILED(browser->Show(window))) return;
        Ref<IShellItem> selected;
        if (FAILED(browser->GetResult(selected.put()))) return;
        PWSTR folder = nullptr;
        if (SUCCEEDED(selected->GetDisplayName(SIGDN_FILESYSPATH, &folder))) {
            auto roots = control_text(window, IDC_MUSIC_FOLDER);
            if (!roots.empty()) roots += L"\r\n";
            roots += folder; SetDlgItemTextW(window, IDC_MUSIC_FOLDER, roots.c_str()); CoTaskMemFree(folder);
        }
    }
    void refresh_rules_controls(HWND window) {
        SetDlgItemTextW(window,IDC_DEFAULT_WEIGHT,weight_text(weights_.fallback()).c_str());
        SetDlgItemTextW(window,IDC_MINIMUM_WEIGHT,weight_text(minimum_weight_).c_str());
        SetDlgItemInt(window,IDC_COOLDOWN,cooldown_,FALSE);
        CheckDlgButton(window,IDC_COOLDOWN_QUALIFIED,cooldown_qualified_only_?BST_CHECKED:BST_UNCHECKED);
        CheckDlgButton(window,IDC_FINITE_PLAYLIST,finite_?BST_CHECKED:BST_UNCHECKED);
        for(const auto id:{IDC_COOLDOWN,IDC_APPLY_COOLDOWN})EnableWindow(GetDlgItem(window,id),!finite_);
        storage_status(window);
    }
    void refresh_storage_controls(HWND window) {
        std::wstring roots;
        for(const auto& root:music_folders_){if(!roots.empty())roots+=L"\r\n";roots+=root.wstring();}
        SetDlgItemTextW(window,IDC_MUSIC_FOLDER,roots.c_str());
        SetDlgItemTextW(window,IDC_DEFAULT_WEIGHT,weight_text(weights_.fallback()).c_str());
        SetDlgItemTextW(window,IDC_MINIMUM_WEIGHT,weight_text(minimum_weight_).c_str());
        CheckDlgButton(window,IDC_SHARE_SETTINGS,share_settings_?BST_CHECKED:BST_UNCHECKED);
        fill_transfer_roots(window);storage_status(window);
    }
    static INT_PTR CALLBACK rules_proc(HWND window,UINT message,WPARAM wparam,LPARAM lparam){
        auto* self=reinterpret_cast<Plugin*>(GetWindowLongPtrW(window,DWLP_USER));
        if(message==WM_INITDIALOG){
            self=reinterpret_cast<Plugin*>(lparam);SetWindowLongPtrW(window,DWLP_USER,lparam);self->rules_dialog_=window;
            self->refresh_rules_controls(window);return TRUE;
        }
        if(!self)return FALSE;
        try {
            if(message==WM_COMMAND && HIWORD(wparam)==BN_CLICKED){
                const auto id=LOWORD(wparam);
                if(id==IDC_APPLY_DEFAULT_WEIGHT)self->apply_default_weight(window);
                else if(id==IDC_APPLY_MINIMUM_WEIGHT)self->apply_minimum_weight(window);
                else if(id==IDC_COOLDOWN_QUALIFIED){self->cooldown_qualified_only_=IsDlgButtonChecked(window,id)==BST_CHECKED;self->recent_tracks_.clear();self->save_preferences();self->changed();self->refresh_cooldown_preview();self->update_monitor();}
                else if(id==IDC_APPLY_COOLDOWN){BOOL valid=FALSE;const auto value=GetDlgItemInt(window,IDC_COOLDOWN,&valid,FALSE);if(!valid || value>10000)throw std::runtime_error("Cooldown must be 0 to 10000");self->set_cooldown(value);}
                else if(id==IDC_FINITE_PLAYLIST){self->set_finite(IsDlgButtonChecked(window,id)==BST_CHECKED);for(const auto control:{IDC_COOLDOWN,IDC_APPLY_COOLDOWN})EnableWindow(GetDlgItem(window,control),!self->finite_);}
                else return FALSE;
                self->settings_window_.feedback(L"Shuffle rules saved.");return TRUE;
            }
            if(message==WM_DESTROY)self->rules_dialog_=nullptr;
        }catch(const std::exception& e){self->settings_window_.feedback(from_utf8(e.what()));}
        return FALSE;
    }
    static INT_PTR CALLBACK storage_proc(HWND window, UINT message, WPARAM wparam, LPARAM lparam) {
        auto* self = reinterpret_cast<Plugin*>(GetWindowLongPtrW(window, DWLP_USER));
        try {
            if (message == WM_INITDIALOG) {
                self = reinterpret_cast<Plugin*>(lparam);
                SetWindowLongPtrW(window, DWLP_USER, lparam); self->storage_dialog_ = window;
                self->refresh_storage_controls(window);return TRUE;
            }
            if (!self) return FALSE;
            if (message == WM_COMMAND) {
                const auto id = LOWORD(wparam);
                if(HIWORD(wparam)!=BN_CLICKED)return FALSE;
                if (id == IDOK || id == IDCANCEL) ShowWindow(self->settings_window_.handle(),SW_HIDE);
                else if(id==IDC_SHARE_SETTINGS){self->share_settings_=IsDlgButtonChecked(window,id)==BST_CHECKED;self->save_preferences();if(self->share_settings_)self->reload_shared_settings();else {self->shared_edits_.clear();self->settings_window_.feedback(L"Sharing is off. Current settings stay on this device.");}}
                else if(id==IDC_RELOAD_SETTINGS){self->reload_shared_settings();self->shared_edits_.clear();}
                else if(id==IDC_PUBLISH_SETTINGS)self->publish_shared_settings();
                else if (id == IDC_BROWSE_MUSIC) self->browse_music_folder(window);
                else if (id == IDC_APPLY_STORAGE) self->apply_storage_dialog(window);
                else if (id == IDC_APPLY_DEFAULT_WEIGHT) self->apply_default_weight(window);
                else if (id == IDC_APPLY_MINIMUM_WEIGHT && HIWORD(wparam) == BN_CLICKED) self->apply_minimum_weight(window);
                else if (id == IDC_IMPORT || id == IDC_EXPORT) self->storage_transfer(window, id == IDC_EXPORT);
                return TRUE;
            }
            if (message == WM_CLOSE) { ShowWindow(self->settings_window_.handle(),SW_HIDE); return TRUE; }
            if (message == WM_DESTROY) self->storage_dialog_ = nullptr;
        } catch (const std::exception& error) {
            if (self) self->log_.write("storage.settings.error", error.what());
            if(self)self->settings_window_.feedback(from_utf8(error.what()));
        }
        return FALSE;
    }
    std::filesystem::path choose_file(HWND window, bool save) {
        wchar_t filename[32768] = L"";
        OPENFILENAMEW options{};
        options.lStructSize = sizeof(options);
        options.hwndOwner = window;
        options.lpstrFilter = L"Track weights (*.tsv)\0*.tsv\0All files\0*.*\0";
        options.lpstrFile = filename;
        options.nMaxFile = static_cast<DWORD>(std::size(filename));
        options.lpstrDefExt = L"tsv";
        options.Flags = OFN_EXPLORER | OFN_NOCHANGEDIR | OFN_PATHMUSTEXIST | (save ? OFN_OVERWRITEPROMPT : OFN_FILEMUSTEXIST);
        return (save ? GetSaveFileNameW(&options) : GetOpenFileNameW(&options)) ? filename : std::filesystem::path{};
    }
    void command(HWND window, int id, int /*notification*/) {
        // Keep the options dialog and folder picker outside the queue lock.
        if (id == IDC_STORAGE) {
            show_settings(2); return;
        }
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        if (id == IDOK && GetFocus() == GetDlgItem(window, IDC_WEIGHT)) {
            apply_editor_weight(window, parse_custom_weight(control_text(window, IDC_WEIGHT))); return;
        }
        if (id == IDOK || id == IDCANCEL) { ShowWindow(settings_window_.handle(),SW_HIDE); return; }
        if (id == IDC_REFRESH) refresh(window);
        if (id == IDC_SELECT_ALL) {
            track_table_.select_all(); selection(window);
        }
        if(id==IDC_APPLY_ADJUSTMENT || id==IDC_RESET_ADJUSTMENT) {
            const auto keys=selected_tracks(window);
            if(!keys.empty()) {
                double percent=0;
                if(id==IDC_APPLY_ADJUSTMENT) {
                    std::wistringstream in(control_text(window,IDC_ADJUSTMENT));in.imbue(std::locale::classic());
                    if(!(in>>percent) || !(in>>std::ws).eof())throw std::runtime_error("Enter signed weight points, for example -0.2 or 0.4.");
                }
                save_adjustment_points(keys,percent);refresh(window);update_monitor();
            }
        }
        if (id == IDC_RESET_WEIGHT) {
            const auto tracks = selected_tracks(window);
            if (!tracks.empty()) {
                storage_.clear_many(tracks);
                changed(); refresh_cooldown_preview(); refresh(window);
                update_monitor();
            }
        }
        if (id == IDC_APPLY_WEIGHT) apply_editor_weight(window, parse_custom_weight(control_text(window, IDC_WEIGHT)));
        if (id >= IDC_EDITOR_WEIGHT_0 && id <= IDC_EDITOR_WEIGHT_10) apply_editor_weight(window, id - IDC_EDITOR_WEIGHT_0);
    }
    static INT_PTR CALLBACK dialog_proc(HWND window, UINT message, WPARAM wparam, LPARAM lparam) {
        auto* self = reinterpret_cast<Plugin*>(GetWindowLongPtrW(window, DWLP_USER));
        try {
            if (message == WM_INITDIALOG) {
                self = reinterpret_cast<Plugin*>(lparam);
                SetWindowLongPtrW(window, DWLP_USER, lparam);
                self->dialog_ = window;
                self->editor_geometry_.clear();GetClientRect(window,&self->editor_client_);
                for(auto child=GetWindow(window,GW_CHILD);child;child=GetWindow(child,GW_HWNDNEXT)){RECT rect{};GetWindowRect(child,&rect);MapWindowPoints(nullptr,window,reinterpret_cast<POINT*>(&rect),2);self->editor_geometry_.push_back({child,rect});}
                self->editor_selection_pending_ = false;
                self->track_table_.attach(GetDlgItem(window, IDC_TRACKS));
                SetWindowSubclass(GetDlgItem(window, IDC_TRACKS), list_proc, 1, 0);
                SendDlgItemMessageW(window, IDC_WEIGHT, EM_SETCUEBANNER, TRUE, reinterpret_cast<LPARAM>(L"e.g. 2.5 or 25"));
                self->refresh(window);
                return TRUE;
            }
            if(self && message==WM_SIZE && !self->editor_geometry_.empty()) {
                RECT client{};GetClientRect(window,&client);const int dx=client.right-self->editor_client_.right,dy=client.bottom-self->editor_client_.bottom;
                LONG list_bottom=self->editor_client_.bottom;
                for(const auto& child:self->editor_geometry_)if(GetDlgCtrlID(child.first)==IDC_TRACKS)list_bottom=child.second.bottom;
                for(const auto& child:self->editor_geometry_) {auto r=child.second;const int id=GetDlgCtrlID(child.first);
                    if(id==IDC_TRACKS){r.right+=dx;r.bottom+=dy;}
                    else if(r.top>=list_bottom){r.top+=dy;r.bottom+=dy;if(id==IDOK || id==IDC_REFRESH){r.left+=dx;r.right+=dx;}if(id==IDC_STATUS)r.right+=dx;}
                    else if(id==IDC_SELECT_ALL){r.left+=dx;r.right+=dx;}
                    MoveWindow(child.first,r.left,r.top,std::max(1L,r.right-r.left),std::max(1L,r.bottom-r.top),TRUE);
                }return TRUE;
            }
            if(self && message==WM_GETMINMAXINFO){RECT minimum{0,0,480,288};MapDialogRect(window,&minimum);AdjustWindowRectEx(&minimum,static_cast<DWORD>(GetWindowLongPtrW(window,GWL_STYLE)),FALSE,0);reinterpret_cast<MINMAXINFO*>(lparam)->ptMinTrackSize={minimum.right-minimum.left,minimum.bottom-minimum.top};return TRUE;}
            if (self && message == WM_COMMAND) { self->command(window, LOWORD(wparam), HIWORD(wparam)); if(HIWORD(wparam)==BN_CLICKED)self->settings_window_.feedback(L"Action applied."); return TRUE; }
            if (self && message == WM_APP + 3) {
                self->editor_selection_pending_ = false; self->selection(window); return TRUE;
            }
            if (self && message == WM_NOTIFY) {
                auto* notification = reinterpret_cast<NMHDR*>(lparam);
                if (notification->idFrom == IDC_TRACKS) {
                    if (notification->code == LVN_COLUMNCLICK) {
                        self->track_table_.sort_by(reinterpret_cast<NMLISTVIEW*>(lparam)->iSubItem);
                        self->refresh(window); return TRUE;
                    }
                    if (notification->code == LVN_ITEMCHANGED && !self->track_table_.updating()) {
                        const auto* change = reinterpret_cast<NMLISTVIEW*>(lparam);
                        if ((change->uChanged & LVIF_STATE) && ((change->uNewState ^ change->uOldState) & LVIS_SELECTED) && !self->editor_selection_pending_) {
                            self->editor_selection_pending_ = true; PostMessageW(window, WM_APP + 3, 0, 0);
                        }
                    }
                    SetWindowLongPtrW(window, DWLP_MSGRESULT, self->track_table_.notify(notification)); return TRUE;
                }
            }
            if (message == WM_CLOSE) { ShowWindow(self->settings_window_.handle(),SW_HIDE); return TRUE; }
            if (self && message == WM_DESTROY) { self->track_table_.detach(); self->dialog_ = nullptr; }
        } catch (const std::exception& error) {
            if (self) self->log_.write("settings.error", error.what());
            if(self)self->settings_window_.feedback(from_utf8(error.what()));
        } catch (...) {
            if (self) self->log_.write("settings.error", "unknown exception");
            if(self)self->settings_window_.feedback(L"Unexpected plugin error. See Diagnostics and logs.");
        }
        return FALSE;
    }
public:
    explicit Plugin(ignorant::UpdateTransport transport = {}, ignorant::UpdateLauncher launcher = {})
        : updater_(ignorant::build_version, std::move(transport)), update_launcher_(std::move(launcher)) {
        statistics_.on_learning_change=[this](const ignorant::StatRecord& r,const std::string& absolute,bool before) {
            // Ledger paths use forward slashes; retain the playlist's exact key for defaults and mean calculation.
            std::string key=absolute;
            auto source_playlist=playlist_for(nullptr);
            if(source_playlist)for(int i=0;i<source_playlist->GetItemCount();++i) {
                Ref<IAIMPPlaylistItem> item;
                if(SUCCEEDED(source_playlist->GetItem(i,IID_IAIMPPlaylistItem,item.out())) && item) {
                    const auto candidate=track_key(item.get());
                    if(statistics_.identity(candidate)==statistics_.identity(absolute)){key=candidate;break;}
                }
            }
            if(before) {
                learning_score_before_=smart_score(key);
                learning_keys_.clear();learning_before_.clear();
                auto playlist=playlist_for(nullptr);
                if(playlist)for(int i=0;i<playlist->GetItemCount();++i) {
                    Ref<IAIMPPlaylistItem> item;
                    if(SUCCEEDED(playlist->GetItem(i,IID_IAIMPPlaylistItem,item.out())) && item)learning_keys_.push_back(track_key(item.get()));
                }
                if(std::find(learning_keys_.begin(),learning_keys_.end(),key)==learning_keys_.end())learning_keys_.push_back(key);
                const auto mean=statistics_.mean(learning_keys_);
                for(const auto& k:learning_keys_)learning_before_[k]=learned_weight(k,mean);
            } else {
                if(r.kind=="F" && statistics_.options.persist) {
                    try {adjustment_storage_.set_many({key},1+std::clamp(learning_score_before_+r.value,-statistics_.options.limit,statistics_.options.limit));}
                    catch(const std::exception& e){storage_error_=from_utf8(e.what());log_.write("learning.save.error",e.what());}
                }
                const auto mean=statistics_.mean(learning_keys_);
                const auto old=learning_before_[key],now=learned_weight(key,mean);
                std::size_t changed=0;
                for(const auto& k:learning_before_)if(std::abs(learned_weight(k.first,mean)-k.second)>1e-9)++changed;
                std::wostringstream text;
                text<<(r.kind=="F"?L"Smart weights: ":L"Listening balance: ")<<from_utf8(r.kind=="F"?r.label:"qualified listen")<<L" - "<<from_utf8(r.title.empty()?key:r.title)
                    <<L": weight "<<display_weight(old)<<L" to "<<display_weight(now)<<L" ("<<(now>=old?L"+":L"")<<display_weight(now-old)<<L"); "<<changed<<L" track(s) changed";
                learning_notice_=text.str();log_.write("learning.change",utf8(learning_notice_));
            }
        };
    }
    HRESULT WINAPI QueryInterface(REFIID iid, void** object) override {
        if (!object) return E_POINTER;
        *object = nullptr;
        if (iid == IID_IUnknown) *object = static_cast<IAIMPPlugin*>(this);
        else if (iid == IID_IAIMPExtensionPlaybackQueue) *object = static_cast<IAIMPExtensionPlaybackQueue*>(this);
        else if (iid == IID_IAIMPExternalSettingsDialog) *object = static_cast<IAIMPExternalSettingsDialog*>(this);
        else if (iid == IID_IAIMPMessageHook) *object = static_cast<IAIMPMessageHook*>(this);
        else return E_NOINTERFACE;
        AddRef();
        return S_OK;
    }
    ULONG WINAPI AddRef() override { return ++references_; }
    ULONG WINAPI Release() override {
        const auto count = --references_;
        if (!count) delete this;
        return count;
    }
    TChar* WINAPI InfoGet(int index) override {
        switch (index) {
        case AIMP_PLUGIN_INFO_NAME: return const_cast<TChar*>(L"Ignorant Shuffle " IGNORANT_SHUFFLE_WINDOWS_VERSION_W);
        case AIMP_PLUGIN_INFO_AUTHOR: return const_cast<TChar*>(L"IgnorantShuffle contributors");
        case AIMP_PLUGIN_INFO_SHORT_DESCRIPTION: return const_cast<TChar*>(L"Weighted shuffle: 0 excludes a track; larger weights play more often.");
        case AIMP_PLUGIN_INFO_FULL_DESCRIPTION: return const_cast<TChar*>(L"Uses AIMP's Shuffle switch. Configure track weights, optional track cooldown, or weighted playlist cycles controlled by AIMP repeat and Play Playlist Once. Custom weights may exceed 10. Weight storage configures the default weight (initially 5) and minimum eligible weight (initially 1, must be greater than 0).");
        default: return nullptr;
        }
    }
    LongWord WINAPI InfoGetCategories() override { return AIMP_PLUGIN_CATEGORY_ADDONS; }
    HRESULT WINAPI Initialize(IAIMPCore* core) override {
        if (!core) return E_POINTER;
        try {
            shutting_down_ = false;
            core->AddRef(); *core_.put() = core;
            playlists_ = query<IAIMPServicePlaylistManager>(core, IID_IAIMPServicePlaylistManager);
            messages_ = query<IAIMPServiceMessageDispatcher>(core, IID_IAIMPServiceMessageDispatcher);
            queue_ = query<IAIMPServicePlaybackQueue2>(core, IID_IAIMPServicePlaybackQueue2);
            player_ = query<IAIMPServicePlayer>(core, IID_IAIMPServicePlayer);
            if (!playlists_ || !messages_ || !queue_) { Finalize(); return E_NOINTERFACE; }
            Ref<IAIMPString> profile;
            if (FAILED(core->GetPath(AIMP_CORE_PATH_PROFILE, profile.put())) || !profile) { Finalize(); return E_FAIL; }
            profile_dir_ = std::filesystem::path(wide(profile.get())) / L"IgnorantShuffle";
            std::filesystem::create_directories(profile_dir_);
            log_file_ = profile_dir_ / L"plugin.log";
            log_.start(log_file_);
            log_.write("plugin.start", "version=" + std::string(ignorant::build_version) + " core=" + ignorant::core_version + " arch=" + std::string(sizeof(void*) == 8 ? "x64" : "x86") + " pid=" + std::to_string(GetCurrentProcessId()));
            preferences_file_ = profile_dir_ / L"preferences.ini";
            load_preferences();
            try { storage_.configure(music_folders_); adjustment_storage_.configure(music_folders_,"IgnorantShuffle.adjustments.tsv"); }
            catch (const std::exception& error) { storage_error_ = from_utf8(error.what()); log_.write("storage.error", error.what()); }
            statistics_.configure(statistics_origin_,profile_dir_/L"statistics-cache",music_folders_);statistics_.poll(true);seed_adjustments();
            try{reload_shared_settings();}catch(const std::exception& e){preferences_error_=from_utf8(e.what());log_.write("settings.shared.error",e.what());}
            save_preferences();
            // Loading the plugin during playback must also cool down the track
            // already playing, even though we missed its stream-start event.
            if (auto current = current_track()) {
                const auto key = track_key(current.get());
                if (!key.empty() && !cooldown_qualified_only_) recent_tracks_.push_back(key);
                commit_finite_start(current);
            }
            if (storage_error_.empty()) refresh_cooldown_preview();
            log_.write("weights.loaded", "entries=" + std::to_string(weights_.entries().size()) + " enabled=" + std::to_string(enabled_));
            const auto result = core->RegisterExtension(IID_IAIMPServicePlaybackQueue, static_cast<IAIMPExtensionPlaybackQueue*>(this));
            if (FAILED(result)) { Finalize(); return result; }
            registered_ = true;
            if (FAILED(messages_->Hook(static_cast<IAIMPMessageHook*>(this)))) { Finalize(); return E_FAIL; }
            hooked_ = true;
            changed();
            next_update_check_ = 0;
            update_tick();
            open_monitor();
            return S_OK;
        } catch (const std::exception& error) {
            log_.write("plugin.initialize.error", error.what());
            OutputDebugStringA(error.what());
            Finalize();
            return E_FAIL;
        } catch (...) { log_.write("plugin.initialize.error", "unknown exception"); Finalize(); return E_FAIL; }
    }
    HRESULT WINAPI Finalize() override {
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        shutting_down_ = true;
        install_requested_ = false; updater_.stop();
        if (hooked_ && messages_) messages_->Unhook(static_cast<IAIMPMessageHook*>(this));
        hooked_ = false;
        statistics_.finish();settings_window_.destroy();statistics_window_.destroy();monitor_.destroy();
        settings_window_.destroy();
        if (update_dialog_) DestroyWindow(update_dialog_);
        if (dialog_) DestroyWindow(dialog_);
        if (storage_dialog_) DestroyWindow(storage_dialog_);
        if (registered_ && core_) core_->UnregisterExtension(static_cast<IAIMPExtensionPlaybackQueue*>(this));
        registered_ = false;
        history_.clear();
        reset_finite_progress();
         editor_playlist_ = {};
        playing_.reset(); audible_.reset(); cursor_source_.reset(); beginning_.reset();
        recent_tracks_.clear(); prepared_track_ = {}; cooldown_preview_ready_ = false;
        queue_refresh_pending_ = false;
        awaiting_stream_start_ = false;
        player_ = {}; queue_ = {}; messages_ = {}; playlists_ = {}; core_ = {};
        log_.write("plugin.stop");
        log_.stop();
        return S_OK;
    }
    void WINAPI SystemNotification(int, IUnknown*) override {}
    void WINAPI CoreMessage(LongWord message, int parameter, void*, HRESULT*) override {
        // Observe only; AIMP must continue receiving its own messages.
        try {
            std::lock_guard<std::recursive_mutex> lock(mutex_);
            if (message == AIMP_MSG_EVENT_STREAM_START || message == AIMP_MSG_EVENT_STREAM_END ||
                message == AIMP_MSG_EVENT_PLAYER_STATE || message == AIMP_MSG_EVENT_PLAYBACK_QUEUE ||
                message == AIMP_MSG_EVENT_LOADED || message == AIMP_MSG_EVENT_TERMINATING ||
                (message == AIMP_MSG_EVENT_PROPERTY_VALUE && parameter == AIMP_MSG_PROPERTY_SHUFFLE))
                log_.write("aimp.event", "message=" + std::to_string(message) + " parameter=" + std::to_string(parameter) + " playing=" + context_id(playing_));
            if(message==AIMP_MSG_CMD_NEXT || message==AIMP_MSG_CMD_PREV || message==AIMP_MSG_CMD_PLAY) {
                manual_switch_until_=GetTickCount64()+5000;manual_backward_=message==AIMP_MSG_CMD_PREV;
            }
            if (message == AIMP_MSG_EVENT_TERMINATING) { shutting_down_ = true; statistics_.finish();settings_window_.destroy();statistics_window_.destroy();monitor_.destroy(); return; }
            if (message == AIMP_MSG_EVENT_LOADED) { open_monitor(); return; }
            if (message == AIMP_MSG_EVENT_STREAM_START) {
                playlist_completed_ = false;
                auto started = prepared_track_ ? prepared_track_ : current_track();
                if (started) {
                    const auto key = track_key(started.get());
                    if (!key.empty()) {
                        if (!cooldown_qualified_only_) recent_tracks_.push_back(key);
                        if (recent_tracks_.size() > 10000) recent_tracks_.pop_front();
                        log_.write("cooldown.played", "history=" + std::to_string(recent_tracks_.size()) + " " + describe_item(started.get()));
                    }
                }
                prepared_track_ = {};
                audible_ = playing_ && started && same_object(playing_->item.get(), started.get()) ? playing_ : nullptr;
                commit_finite_start(started);
                awaiting_stream_start_ = false;
                count_next_roll(audible_);
                statistics_tick(true);
                if(audible_ && audible_->incoming_fallback)statistics_.counter("cooldown_fallback",track_key(started.get()));
                selected_replay_=selected_automatic_=false;manual_switch_until_=0;manual_backward_=false;
                log_.write("playback.commit", "context=" + context_id(audible_));
                flush_queue_refresh();
            }
            if(message==AIMP_MSG_EVENT_PLAYER_STATE || message==AIMP_MSG_EVENT_PLAYING_FILE_INFO || (message==AIMP_MSG_EVENT_PROPERTY_VALUE && parameter==AIMP_MSG_PROPERTY_VOLUME))statistics_tick();
            if (message == AIMP_MSG_EVENT_PROPERTY_VALUE &&
                (parameter == AIMP_MSG_PROPERTY_SHUFFLE || parameter == AIMP_MSG_PROPERTY_REPEAT ||
                 (parameter == AIMP_MSG_PROPERTY_ACTION_ON_END_OF_PLAYLIST && !finite_))) {
                reset_finite_progress();
                changed();
            }
            // AIMP briefly reports STOPPED before STREAM_END and OnSelect even
            // during automatic transitions. Only a stream end without a next
            // track confirms that playback has actually finished.
            if (message == AIMP_MSG_EVENT_STREAM_END && cycle_mode() && !(parameter & AIMP_MES_HAS_NEXT_TRACK) && !awaiting_stream_start_) {
                log_.write("shuffle.finite.reset", "reason=stream_ended_without_next flags=" + std::to_string(parameter));
                const bool completed = finite_ && audible_ && audible_->pass_end && audible_->finite_pool.positive > 0;
                reset_finite_progress();
                playlist_completed_ = completed;
                history_.clear(); playing_.reset(); audible_.reset(); cursor_source_.reset(); beginning_.reset();
                queue_refresh_pending_ = false;
            }
            if (message == AIMP_MSG_EVENT_STREAM_START || message == AIMP_MSG_EVENT_PLAYER_STATE ||
                message == AIMP_MSG_EVENT_PLAYING_FILE_INFO || message == AIMP_MSG_EVENT_PLAYBACK_QUEUE ||
                message == AIMP_MSG_EVENT_PROPERTY_VALUE) request_monitor_update();
        } catch (...) { log_.write("aimp.event.error", "floating-window update failed"); OutputDebugStringW(L"IgnorantShuffle: could not update floating window.\n"); }
    }
    void WINAPI Show(HWND parent) override {
        if (!core_) return;
        INITCOMMONCONTROLSEX controls{sizeof(controls), ICC_LISTVIEW_CLASSES};
        if (!InitCommonControlsEx(&controls)) return;
        open_monitor();
        (void)parent; show_settings();
    }
    HRESULT WINAPI GetNext(IUnknown* current, LongWord flags, IAIMPPlaybackQueueItem* output) override {
        if (!output) return FALSE;
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        const auto active = playlists_ && weighted_active();
        log_.write("queue.next.request", "active=" + std::to_string(active) + " flags=" + std::to_string(flags) + " playing=" + context_id(playing_) + ' ' + describe_item(current));
        if (!active) return FALSE;
        try {
            auto playlist = playlist_for(current);
            if (!playlist) { log_.write("queue.next.stop", "reason=source_playlist_unavailable"); return handled({}, output); }
            auto source = source_for(current, flags, playlist);
            if (flags == AIMP_PLAYBACKQUEUE_FLAGS_START_FROM_CURSOR) cursor_source_ = source;
            auto next = choose_next(source, playlist);
            count_next_roll(source);
            return handled(next, output);
        } catch (const std::exception& error) { log_.write("queue.next.error", error.what()); return handled({}, output); }
        catch (...) { log_.write("queue.next.error", "unknown exception"); return handled({}, output); }
    }
    HRESULT WINAPI GetPrev(IUnknown* current, LongWord flags, IAIMPPlaybackQueueItem* output) override {
        if (!output) return FALSE;
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        log_.write("queue.previous.request", "flags=" + std::to_string(flags) + " playing=" + context_id(playing_) + ' ' + describe_item(current));
        if (!playlists_ || !weighted_active()) return FALSE;
        try {
            auto playlist = playlist_for(current);
            if (!playlist) return handled({}, output);
            auto source = source_for(current, flags, playlist);
            auto previous = source ? source->previous.lock() : nullptr;
            if (!previous || !previous->item) return handled({}, output);
            if (effective_weight(track_key(previous->item.get())).weight < minimum_weight_) return handled({}, output);
            // Re-resolve membership so deleted items cannot be returned from history.
            if (!playlist_for(previous->item.get())) return handled({}, output);
            log_.write("queue.previous.choice", "source=" + context_id(source) + " previous=" + context_id(previous));
            return handled(previous, output, true);
        } catch (...) { log_.write("queue.previous.error", "could not resolve history"); return handled({}, output); }
    }
    void WINAPI OnSelect(IAIMPPlaylistItem* item, IAIMPPlaybackQueueItem* output) override {
        // Manual selections remain available, including tracks with zero weight.
        std::lock_guard<std::recursive_mutex> lock(mutex_);
        if (!output || !item || !playlists_) return;
        try {
            prepared_track_ = query<IAIMPPlaylistItem>(item, IID_IAIMPPlaylistItem);
            if (!weighted_active()) { request_monitor_update(); return; }
            auto track = query<IAIMPPlaylistItem>(item, IID_IAIMPPlaylistItem);
            auto playlist = playlist_for(item);
            bool history_navigation = false;
            auto selected = occurrence_from(output, &history_navigation);
            const auto previous = playing_;
            log_.write("queue.select", "previous=" + context_id(previous) + " supplied=" + context_id(selected) + " started=" + std::to_string(selected && selected->started) + " history=" + std::to_string(history_navigation) + ' ' + describe_item(item));
            // AIMP notifies once when preparing a track and again just before
            // STREAM_START. The second notification is the same playback, not
            // an automatic repeat. Do not consume the next node or erase it.
            if (awaiting_stream_start_ && playing_ && (!selected || selected == playing_) && !history_navigation && same_object(playing_->item.get(), item)) {
                log_.write("queue.select.duplicate", "context=" + context_id(playing_) + " awaiting_stream_start=1");
                if (!selected) publish(playing_, output);
                request_monitor_update();
                return;
            }
            // Some host paths omit CUSTOM at the playback boundary. Only adopt
            // the expected, unplayed successor, never a completed history entry.
            // Its outgoing decision may already have been prefetched by AIMP.
            auto expected = previous ? previous->next.lock() : beginning_ ? beginning_->next.lock() : nullptr;
            if ((!expected || expected->started || !same_object(expected->item.get(), item)) && cursor_source_) {
                auto cursor_next = cursor_source_->next.lock();
                if (cursor_next && !cursor_next->started && same_object(cursor_next->item.get(), item)) expected = cursor_next;
            }
            if ((!selected || selected->started || !same_object(selected->item.get(), item)) && !history_navigation &&
                expected && !expected->started && same_object(expected->item.get(), item)) {
                selected = expected;
                log_.write("queue.select.recovered", "context=" + context_id(selected) + " reason=expected_pending_successor");
            }
            selected_automatic_=selected && !selected->started && selected->planned && !history_navigation;
            selected_replay_=history_navigation || (!selected_automatic_ && previous && same_object(previous->item.get(),item));
            if (selected && (!selected->started || history_navigation) && same_object(selected->item.get(), item)) playing_ = selected;
            else if (playlist) {
                playing_ = remember(std::move(track), std::move(playlist));
                if (previous && same_object(previous->playlist.get(), playing_->playlist.get())) playing_->previous = previous;
                // Lookahead may alias two occurrences of one IAIMPPlaylistItem.
                // If an already played context comes back, discard the host's
                // remaining cached chain after OnSelect has returned.
                if (selected && selected->started) queue_refresh_pending_ = true;
            }
            if (playing_) {
                if (cycle_mode()) ensure_pass(playing_, playing_->playlist);
                playing_->started = true; playing_->planned = true;
            }
            awaiting_stream_start_ = true;
            // A Previous request authorizes one history navigation, not unlimited
            // reuse if AIMP later repeats this queue entry automatically.
            if (playing_) publish(playing_, output);
            log_.write("queue.select.active", "context=" + context_id(playing_) + " decision_ready=" + std::to_string(playing_ && playing_->decision_ready) + " refresh_pending=" + std::to_string(queue_refresh_pending_));
            beginning_.reset();
            request_monitor_update();
        } catch (const std::exception& error) { log_.write("queue.select.error", error.what()); }
        catch (...) { log_.write("queue.select.error", "unknown exception"); OutputDebugStringW(L"IgnorantShuffle: could not remember manual selection.\n"); }
    }
};
}

extern "C" HRESULT WINAPI AIMPPluginGetHeader(IAIMPPlugin** header) {
    if (!header) return E_POINTER;
    *header = nullptr;
    try { *header = new Plugin; return S_OK; }
    catch (...) { return E_OUTOFMEMORY; }
}
BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID) {
    if (reason == DLL_PROCESS_ATTACH) module = instance;
    return TRUE;
}
