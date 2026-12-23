// Clean-room GPLv3 synthetic conformance plugin: Federated HLS + Settings + LAN Opt-in
source.enable = function(config, settings, savedState) {
    source._base = settings.instanceUrl || config.constants.defaultInstance;
};
source.getHome = function() {
    const r = http.GET(source._base + "/api/videos");
    const data = JSON.parse(r.body);
    const items = data.items.map(function(v) {
        return new PlatformVideo({
            id: new PlatformID("fed", v.id, plugin.config.id),
            name: v.title,
            url: source._base + "/w/" + v.id,
            author: new PlatformAuthorLink(new PlatformID("fed", v.channelId, plugin.config.id), v.channel, source._base + "/c/" + v.channelId, null),
            thumbnails: new Thumbnails([new Thumbnail(v.thumb, 480)]),
            duration: v.duration
        });
    });
    return new VideoPager(items, false);
};
source.isContentDetailsUrl = function(url) { return url.indexOf("/w/") >= 0; };
source.getContentDetails = function(url) {
    const r = http.GET(source._base + "/api/video/1");
    const v = JSON.parse(r.body);
    return new PlatformVideoDetails({
        id: new PlatformID("fed", v.id, plugin.config.id),
        name: v.title,
        url: url,
        duration: v.duration,
        video: new VideoSourceDescriptor([new HLSSource("Master", v.duration, v.hlsUrl)])
    });
};
