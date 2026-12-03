package io.iwork.model;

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

    record View(long revision, String provider, String instanceUrl, boolean hasKey) {}

    record Change(long revision, String provider, String instanceUrl, String apiKey) {}

    private record Settings(long revision, String provider, String url, String key) {
        View view() {
            return new View(revision, provider, url, !key.isBlank());
        }
    }

    private Settings read(boolean lock) {
        return db.queryForObject(
                "SELECT revision,provider,instance_url,encrypted_key FROM web_search_settings WHERE id=1"
                        + (lock ? " FOR UPDATE" : ""),
                (r, n) -> {
                    long revision = r.getLong(1);
                    if (revision == 0) {
                        String provider =
                                env.getProperty("IWORK_SEARCH_PROVIDER", "")
                                        .strip()
                                        .toLowerCase(Locale.ROOT);
                        String url =
                                provider.equals("searxng")
                                        ? env.getProperty("IWORK_SEARXNG_URL", "")
                                        : "";
                        String key =
                                env.getProperty(
                                        "IWORK_" + provider.toUpperCase(Locale.ROOT) + "_API_KEY",
                                        "");
                        return new Settings(0, provider, url, key);
                    }
                    String provider = r.getString(2), url = r.getString(3), cipher = r.getString(4);
                    return new Settings(
                            revision,
                            provider,
                            url,
                            cipher == null
                                    ? ""
                                    : credentials.decryptBound(
                                            "web-search:" + provider, url, cipher));
                });
    }

    public WebSearch forTask() {
        Settings s = read(false);
        return new WebSearch(json, s.provider, s.url, s.key);
    }

    private void admin(Caller caller) {
        var live = identity.verify(caller, true);
        if (!live.role().equals("ADMIN") || live.mustChangePassword())
            throw new ApiFailure(403, "forbidden");
    }

    @Transactional
    View view(Caller caller) {
        admin(caller);
        return read(false).view();
    }

    @Transactional
    View save(Caller caller, Change change) {
        admin(caller);
        Settings old = read(true);
        if (old.revision != change.revision) throw new ApiFailure(409, "search_settings_changed");
        String provider = change.provider;
        if (provider == null
                || !Set.of("", "serper", "searxng", "tavily", "keenable").contains(provider))
            throw new ApiFailure(400, "invalid_search_settings");
        String url =
                "searxng".equals(provider) && change.instanceUrl != null
                        ? change.instanceUrl.strip()
                        : "";
        boolean same = old.provider.equals(provider) && old.url.equals(url);
        String key =
                provider.isEmpty()
                        ? ""
                        : change.apiKey != null ? change.apiKey.strip() : same ? old.key : "";
        if (url.length() > 2048
                || key.length() > 4096
                || !key.chars().allMatch(c -> c >= 33 && c <= 126))
            throw new ApiFailure(400, "invalid_search_settings");
        try {
            new WebSearch(json, provider, url, key);
        } catch (IllegalArgumentException ex) {
            throw new ApiFailure(400, "invalid_search_settings");
        }
        String cipher =
                key.isEmpty() ? null : credentials.encryptBound("web-search:" + provider, url, key);
        db.update(
                "UPDATE web_search_settings SET revision=revision+1,provider=?,instance_url=?,encrypted_key=? WHERE id=1",
                provider,
                url,
                cipher);
        return new View(old.revision + 1, provider, url, !key.isEmpty());
    }
}
