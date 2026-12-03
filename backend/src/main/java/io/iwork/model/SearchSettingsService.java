package io.iwork.model;

import io.iwork.agent.WebFetch;
import io.iwork.agent.WebSearch;
import io.iwork.identity.*;
import java.util.Locale;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class SearchSettingsService {
    private final JdbcTemplate db;
    private final Environment env;
    private final IdentityService identity;
    private final ModelCredentials credentials;
    private final ObjectMapper json;

    SearchSettingsService(
            JdbcTemplate db,
            Environment env,
            IdentityService identity,
            ModelCredentials credentials,
            ObjectMapper json) {
        this.db = db;
        this.env = env;
        this.identity = identity;
        this.credentials = credentials;
        this.json = json;
    }

    record View(
            long revision,
            String provider,
            String instanceUrl,
            boolean hasKey,
            String internalNetworks) {}

    record Change(
            long revision,
            String provider,
            String instanceUrl,
            String apiKey,
            String internalNetworks) {}

    private record Settings(
            long revision, String provider, String url, String key, String networks) {
        View view() {
            return new View(revision, provider, url, !key.isBlank(), networks);
        }
    }

    enum Kind {
        SEARCH(1, "web-search:", "IWORK_SEARCH_PROVIDER"),
        FETCH(2, "web-fetch:", "IWORK_FETCH_PROVIDER");
        final int id;
        final String binding;
        final String envName;

        Kind(int id, String binding, String envName) {
            this.id = id;
            this.binding = binding;
            this.envName = envName;
        }
    }

    private Settings read(Kind kind, boolean lock) {
        return db.queryForObject(
                "SELECT revision,provider,instance_url,encrypted_key,internal_networks FROM web_search_settings WHERE id=?"
                        + (lock ? " FOR UPDATE" : ""),
                (r, n) -> {
                    long revision = r.getLong(1);
                    String networks = kind == Kind.FETCH ? r.getString(5) : "";
                    if (networks == null)
                        networks = env.getProperty("IWORK_FETCH_INTERNAL_NETWORKS", "");
                    if (revision == 0) {
                        String provider =
                                env.getProperty(kind.envName, "").strip().toLowerCase(Locale.ROOT);
                        String url =
                                provider.equals("searxng")
                                        ? env.getProperty("IWORK_SEARXNG_URL", "")
                                        : "";
                        String key =
                                env.getProperty(
                                        "IWORK_" + provider.toUpperCase(Locale.ROOT) + "_API_KEY",
                                        "");
                        return new Settings(
                                0, provider, url, provider.equals("builtin") ? "" : key, networks);
                    }
                    String provider = r.getString(2), url = r.getString(3), cipher = r.getString(4);
                    return new Settings(
                            revision,
                            provider,
                            url,
                            cipher == null
                                    ? ""
                                    : credentials.decryptBound(
                                            kind.binding + provider, url, cipher),
                            networks);
                },
                kind.id);
    }

    public WebSearch forTask() {
        Settings s = read(Kind.SEARCH, false);
        return new WebSearch(json, s.provider, s.url, s.key);
    }

    public WebFetch fetchForTask() {
        Settings s = read(Kind.FETCH, false);
        return new WebFetch(json, s.provider, s.key, s.networks);
    }

    private void admin(Caller caller) {
        var live = identity.verify(caller, true);
        if (!live.role().equals("ADMIN") || live.mustChangePassword())
            throw new ApiFailure(403, "forbidden");
    }

    @Transactional
    View view(Caller caller, Kind kind) {
        admin(caller);
        return read(kind, false).view();
    }

    @Transactional
    View save(Caller caller, Change change, Kind kind) {
        admin(caller);
        Settings old = read(kind, true);
        if (old.revision != change.revision) throw new ApiFailure(409, "search_settings_changed");
        String provider = change.provider;
        var providers =
                kind == Kind.SEARCH
                        ? Set.of("", "serper", "searxng", "tavily", "keenable")
                        : Set.of("", "builtin", "serper", "firecrawl", "tavily", "keenable");
        if (provider == null || !providers.contains(provider))
            throw new ApiFailure(400, "invalid_search_settings");
        String url =
                "searxng".equals(provider) && change.instanceUrl != null
                        ? change.instanceUrl.strip()
                        : "";
        boolean same = old.provider.equals(provider) && old.url.equals(url);
        String key =
                (provider.isEmpty() || provider.equals("builtin"))
                        ? ""
                        : change.apiKey != null ? change.apiKey.strip() : same ? old.key : "";
        if (url.length() > 2048
                || key.length() > 4096
                || !key.chars().allMatch(c -> c >= 33 && c <= 126))
            throw new ApiFailure(400, "invalid_search_settings");
        String networks = old.networks;
        if (kind == Kind.FETCH && provider.equals("builtin") && change.internalNetworks != null) {
            try {
                networks = WebFetch.normalizeNetworks(change.internalNetworks);
            } catch (IllegalArgumentException e) {
                throw new ApiFailure(400, "invalid_fetch_networks");
            }
        }
        try {
            if (kind == Kind.FETCH) new WebFetch(json, provider, key, networks);
            else new WebSearch(json, provider, url, key);
        } catch (IllegalArgumentException ex) {
            throw new ApiFailure(400, "invalid_search_settings");
        }
        String cipher =
                key.isEmpty() ? null : credentials.encryptBound(kind.binding + provider, url, key);
        db.update(
                "UPDATE web_search_settings SET revision=revision+1,provider=?,instance_url=?,encrypted_key=?,internal_networks=? WHERE id=?",
                provider,
                url,
                cipher,
                networks,
                kind.id);
        return new View(old.revision + 1, provider, url, !key.isEmpty(), networks);
    }
}
