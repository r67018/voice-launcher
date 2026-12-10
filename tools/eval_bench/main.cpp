#include "transcribe.h"

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>
#include <unordered_map>
#include <vector>

extern "C" {
TRANSCRIBE_API int transcribe_cohere_v2_set_candidates(struct transcribe_session * session,
                                                       const char * const *        candidates,
                                                       int                         n_candidates);
TRANSCRIBE_API float transcribe_cohere_v2_last_avg_logp(const struct transcribe_session * session);
TRANSCRIBE_API float transcribe_cohere_v2_last_beam_margin(const struct transcribe_session * session);
TRANSCRIBE_API float transcribe_cohere_v2_last_min_tok_logp(const struct transcribe_session * session);
TRANSCRIBE_API int transcribe_cohere_v2_last_nbest_count(const struct transcribe_session * session);
TRANSCRIBE_API const char * transcribe_cohere_v2_last_nbest_text(const struct transcribe_session * session, int index);
TRANSCRIBE_API float transcribe_cohere_v2_last_nbest_avg_logp(const struct transcribe_session * session, int index);
TRANSCRIBE_API int transcribe_sensevoice_set_candidates(struct transcribe_session * session,
                                                        const char * const *        candidates,
                                                        int                         n_candidates);
TRANSCRIBE_API float transcribe_sensevoice_last_avg_logp(const struct transcribe_session * session);
}

static bool load_wav_16k(const std::string & path, std::vector<float> & out) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return false;
    char hdr[44];
    f.read(hdr, 44);
    if (!f) return false;
    uint32_t data_size = 0;
    std::memcpy(&data_size, hdr + 40, 4);
    size_t n = data_size / 2;
    std::vector<int16_t> raw(n);
    f.read(reinterpret_cast<char *>(raw.data()), static_cast<std::streamsize>(n * 2));
    out.resize(n);
    for (size_t i = 0; i < n; ++i) {
        out[i] = static_cast<float>(raw[i]) / 32768.0f;
    }
    return true;
}

static std::string normalize_key(const std::string & s) {
    std::string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size();) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        if (c < 128) {
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                out.push_back(static_cast<char>(c));
            } else if (c >= 'A' && c <= 'Z') {
                out.push_back(static_cast<char>(c - 'A' + 'a'));
            }
            ++i;
        } else {
            if (i + 2 < s.size()) {
                std::string ch = s.substr(i, 3);
                if (ch == "。" || ch == "、" || ch == "！" || ch == "？" || ch == "　") {
                    i += 3;
                    continue;
                }
            }
            out.push_back(static_cast<char>(c));
            ++i;
        }
    }
    return out;
}

static void quiet_log(transcribe_log_level level, const char * msg, void * userdata) {
    bool verbose = userdata != nullptr;
    if (verbose || level == TRANSCRIBE_LOG_LEVEL_ERROR) {
        std::fprintf(stderr, "[lib] %s\n", msg ? msg : "");
    }
}

int main(int argc, char ** argv) {
    std::string model_path = "models/cohere-transcribe-2.0-nano-Q8_0.gguf";
    std::string data_dir   = "eval_data";
    std::string cand_file  = "eval_data/candidates.txt";
    std::string lang       = "";
    int         pad        = 2400;
    int         threads    = 8;
    int         limit      = 0;
    bool        use_trie   = true;
    bool        use_hpf    = false;
    bool        verbose    = false;

    for (int i = 1; i < argc; ++i) {
        std::string a = argv[i];
        if (a == "--model" && i + 1 < argc) model_path = argv[++i];
        else if (a == "--data" && i + 1 < argc) data_dir = argv[++i];
        else if (a == "--candidates" && i + 1 < argc) cand_file = argv[++i];
        else if (a == "--lang" && i + 1 < argc) lang = argv[++i];
        else if (a == "--pad" && i + 1 < argc) pad = std::stoi(argv[++i]);
        else if (a == "--threads" && i + 1 < argc) threads = std::stoi(argv[++i]);
        else if (a == "--limit" && i + 1 < argc) limit = std::stoi(argv[++i]);
        else if (a == "--no-trie") use_trie = false;
        else if (a == "--hpf") use_hpf = true;
        else if (a == "--verbose") verbose = true;
    }

    transcribe_log_set(quiet_log, verbose ? reinterpret_cast<void *>(1) : nullptr);

    std::unordered_map<std::string, std::string> key_to_pkg;
    std::unordered_map<std::string, std::string> pkg_to_label;
    {
        std::ifstream f(data_dir + "/apps.tsv");
        std::string line;
        while (std::getline(f, line)) {
            if (line.empty()) continue;
            size_t t1 = line.find('\t');
            if (t1 == std::string::npos) continue;
            size_t t2 = line.find('\t', t1 + 1);
            std::string pkg   = line.substr(0, t1);
            std::string label = (t2 == std::string::npos) ? line.substr(t1 + 1) : line.substr(t1 + 1, t2 - t1 - 1);
            std::string als   = (t2 == std::string::npos) ? "" : line.substr(t2 + 1);
            pkg_to_label[pkg] = label;
            std::string nk    = normalize_key(label);
            if (!nk.empty()) key_to_pkg[nk] = pkg;
            std::stringstream ss(als);
            std::string al;
            while (std::getline(ss, al, '|')) {
                std::string ak = normalize_key(al);
                if (!ak.empty() && key_to_pkg.find(ak) == key_to_pkg.end()) {
                    key_to_pkg[ak] = pkg;
                }
            }
        }
    }

    struct transcribe_model_load_params lp;
    transcribe_model_load_params_init(&lp);
    struct transcribe_session_params sp;
    transcribe_session_params_init(&sp);
    sp.n_threads = threads;

    struct transcribe_session * session = nullptr;
    if (transcribe_open(model_path.c_str(), &lp, &sp, &session) != TRANSCRIBE_OK || !session) {
        std::fprintf(stderr, "Failed to open %s\n", model_path.c_str());
        return 1;
    }

    const char * arch = transcribe_model_arch_string(transcribe_get_model(session));
    bool is_sv = arch && std::strcmp(arch, "sensevoice") == 0;

    if (use_trie) {
        std::vector<std::string> cands;
        std::ifstream f(cand_file);
        std::string line;
        while (std::getline(f, line)) {
            if (!line.empty()) cands.push_back(line);
        }
        std::vector<const char *> ptrs;
        ptrs.reserve(cands.size());
        for (const auto & s : cands) ptrs.push_back(s.c_str());
        int nodes = is_sv
            ? transcribe_sensevoice_set_candidates(session, ptrs.data(), static_cast<int>(ptrs.size()))
            : transcribe_cohere_v2_set_candidates(session, ptrs.data(), static_cast<int>(ptrs.size()));
        std::printf("Loaded %s (%s), trie: %zu cands -> %d nodes\n", model_path.c_str(), arch, cands.size(), nodes);
    } else {
        std::printf("Loaded %s (%s), UNCONSTRAINED\n", model_path.c_str(), arch);
    }

    struct Item { std::string wav, pkg, label; };
    std::vector<Item> items;
    {
        std::ifstream f(data_dir + "/recordings/manifest.tsv");
        std::string line;
        while (std::getline(f, line)) {
            if (line.empty()) continue;
            size_t t1 = line.find('\t');
            size_t t2 = line.find('\t', t1 + 1);
            if (t1 == std::string::npos || t2 == std::string::npos) continue;
            items.push_back({ line.substr(0, t1), line.substr(t1 + 1, t2 - t1 - 1), line.substr(t2 + 1) });
        }
        if (limit > 0 && static_cast<int>(items.size()) > limit) {
            items.resize(static_cast<size_t>(limit));
        }
    }

    int ok = 0;
    int ok_top3 = 0;
    std::vector<double> times;
    for (const auto & it : items) {
        std::vector<float> pcm;
        if (!load_wav_16k(data_dir + "/recordings/" + it.wav, pcm)) {
            std::printf("[ERR ] %s failed to read\n", it.wav.c_str());
            continue;
        }
        if (use_hpf && !pcm.empty()) {
            // 1st-order ~80Hz high-pass filter at 16kHz (RC = 1 / (2*pi*80), a = RC / (RC + dt) = 0.9695)
            float prev_x = pcm[0];
            float prev_y = 0.0f;
            for (size_t i = 0; i < pcm.size(); ++i) {
                float x = pcm[i];
                float y = 0.9695f * (prev_y + x - prev_x);
                pcm[i] = y;
                prev_x = x;
                prev_y = y;
            }
        }
        std::vector<float> padded(pcm.size() + static_cast<size_t>(pad) * 2, 0.0f);
        std::copy(pcm.begin(), pcm.end(), padded.begin() + pad);

        struct transcribe_run_params rp;
        transcribe_run_params_init(&rp);
        rp.timestamps       = TRANSCRIBE_TIMESTAMPS_NONE;
        rp.transcript_style = TRANSCRIBE_TRANSCRIPT_STYLE_CLEAN;
        rp.language         = lang.empty() ? nullptr : lang.c_str();
        if (is_sv) rp.itn = TRANSCRIBE_ITN_MODE_OFF;

        auto t0 = std::chrono::steady_clock::now();
        transcribe_run(session, padded.data(), static_cast<int>(padded.size()), &rp);
        auto t1 = std::chrono::steady_clock::now();
        double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
        times.push_back(ms);

        const char * raw = transcribe_full_text(session);
        std::string text = raw ? raw : "";
        float logp = is_sv ? transcribe_sensevoice_last_avg_logp(session) : transcribe_cohere_v2_last_avg_logp(session);
        float margin = is_sv ? 0.0f : transcribe_cohere_v2_last_beam_margin(session);
        float minlp = is_sv ? 0.0f : transcribe_cohere_v2_last_min_tok_logp(session);
        int dur_ms = static_cast<int>((pcm.size() * 1000) / 16000);

        std::string nk = normalize_key(text);
        auto mit = key_to_pkg.find(nk);
        std::string matched_pkg = (mit != key_to_pkg.end()) ? mit->second : "";
        bool hit = (matched_pkg == it.pkg);
        if (hit) ++ok;

        bool hit3 = hit;
        std::string nbest_dbg;
        if (!is_sv) {
            int nb = transcribe_cohere_v2_last_nbest_count(session);
            for (int k = 0; k < nb; ++k) {
                std::string nt = transcribe_cohere_v2_last_nbest_text(session, k);
                float nlp = transcribe_cohere_v2_last_nbest_avg_logp(session, k);
                auto nit = key_to_pkg.find(normalize_key(nt));
                if (nit != key_to_pkg.end() && nit->second == it.pkg) hit3 = true;
                if (!hit) {
                    char b[64];
                    std::snprintf(b, sizeof(b), "%.2f", nlp);
                    if (k > 0) nbest_dbg += ", ";
                    nbest_dbg += "'" + nt + "'=" + b;
                }
            }
        }
        if (hit3) ++ok_top3;

        std::printf("[%s] %s (%4.0fms, dur=%4dms, logp=%5.2f, mgn=%4.2f, minlp=%6.2f) exp='%s' got='%s'%s%s\n",
                    hit ? " OK " : "MISS",
                    it.wav.c_str(), ms, dur_ms, logp, margin, minlp,
                    it.label.c_str(), text.c_str(),
                    (!hit && !matched_pkg.empty()) ? (" -> " + pkg_to_label[matched_pkg]).c_str() : "",
                    (!hit && !nbest_dbg.empty()) ? (" | top3=[" + nbest_dbg + "]").c_str() : "");
    }

    double sum = 0.0;
    for (double t : times) sum += t;
    std::sort(times.begin(), times.end());
    double med = times.empty() ? 0.0 : times[times.size() / 2];
    double p95 = times.empty() ? 0.0 : times[(times.size() * 95) / 100];
    std::printf("\n=== SUMMARY: %d / %zu (%.1f%%) | top3=%d/%zu (%.1f%%) | avg=%.0fms med=%.0fms p95=%.0fms ===\n",
                ok, items.size(), items.empty() ? 0.0 : (100.0 * ok / items.size()),
                ok_top3, items.size(), items.empty() ? 0.0 : (100.0 * ok_top3 / items.size()),
                times.empty() ? 0.0 : (sum / times.size()), med, p95);

    transcribe_session_free(session);
    return 0;
}
