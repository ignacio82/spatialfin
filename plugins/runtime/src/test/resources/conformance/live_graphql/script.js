// Clean-room GPLv3 synthetic conformance plugin: Live GraphQL + RequestModifier
source.enable = function(config) {
    source._base = config.constants.apiBase;
};
source.getHome = function() {
    const r = http.POST(source._base + "/gql", JSON.stringify({ query: "{ live { id title } }" }), { "Client-ID": "cleanroom" });
    const data = JSON.parse(r.body);
    return new VideoPager(data.live.map(function(s) {
        return new PlatformVideo({
            id: new PlatformID("live", s.id, plugin.config.id),
            name: s.title,
            url: source._base + "/live/" + s.id,
            isLive: true
        });
    }), false);
};
source.getContentDetails = function(url) {
    return new PlatformVideoDetails({
        id: new PlatformID("live", "ch1", plugin.config.id),
        name: "Live Stream",
        url: url,
        isLive: true,
        video: new VideoSourceDescriptor([
            new HLSSource({
                name: "Live HLS",
                url: source._base + "/live/ch1.m3u8",
                requestModifier: new RequestModifier({ headers: { "Referer": source._base, "Origin": source._base } })
            })
        ])
    });
};
