const url = new URL(window.location.href);
const download = document.getElementById("download");

if (url.searchParams.get("descarga") === "1") {
    url.searchParams.delete("descarga");
    window.history.replaceState(null, "", url);
    window.setTimeout(() => window.location.assign(download.href), 400);
}
