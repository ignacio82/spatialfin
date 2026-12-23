// Clean-room GPLv3 synthetic conformance plugin: Audio-only + Playlists + Search Filters
source.enable = function(config) {
    source._base = config.constants.apiBase;
};
source.getSearchCapabilities = function() {
    return new ResultCapabilities(
        ["Tracks", "Playlists"],
        ["Popular", "Recent"],
        [new FilterGroup("Genre", [new FilterCapability("Ambient", "ambient"), new FilterCapability("Jazz", "jazz")], false, "genre")]
    );
};
source.search = function(query, type, sort, filters) {
    return new VideoPager([
        new PlatformVideo({
            id: new PlatformID("aud", "t1", plugin.config.id),
            name: "Track: " + query,
            url: source._base + "/track/t1",
            duration: 210
        })
    ], false);
};
source.getPlaylist = function(url) {
    return new PlatformPlaylistDetails({
        id: new PlatformID("aud", "pl1", plugin.config.id),
        name: "Focus Mix",
        url: url,
        videoCount: 1,
        contents: new VideoPager([
            new PlatformVideo({ id: new PlatformID("aud", "t1", plugin.config.id), name: "Track One", url: source._base + "/track/t1", duration: 210 })
        ], false)
    });
};
source.getContentDetails = function(url) {
    return new PlatformVideoDetails({
        id: new PlatformID("aud", "t1", plugin.config.id),
        name: "Track One",
        url: url,
        duration: 210,
        video: new UnMuxVideoSourceDescriptor([], [
            new AudioUrlSource({ name: "MP3 320k", url: source._base + "/audio/t1.mp3", bitrate: 320000, container: "audio/mpeg" })
        ])
    });
};
