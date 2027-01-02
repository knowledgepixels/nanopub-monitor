(function () {
  "use strict";

  // The parts of the page that show live figures. The page is fetched again and these are
  // taken over from it, so the server has nothing to keep for a visitor between requests.
  var LIVE_PART_IDS = ["counts", "services"];
  var REFRESH_INTERVAL_MS = 10000;
  var refreshing = false;

  function takeOver(freshDocument) {
    LIVE_PART_IDS.forEach(function (id) {
      var current = document.getElementById(id);
      var fresh = freshDocument.getElementById(id);
      if (current === null || fresh === null) {
        return;
      }
      var nodes = Array.prototype.map.call(fresh.childNodes, function (node) {
        return document.importNode(node, true);
      });
      current.replaceChildren.apply(current, nodes);
    });
  }

  function refresh() {
    if (refreshing) {
      return;
    }
    refreshing = true;
    fetch(window.location.pathname + window.location.search, {cache: "no-store", headers: {"Accept": "text/html"}})
      .then(function (response) {
        if (!response.ok) {
          throw new Error("Page request failed with HTTP " + response.status);
        }
        return response.text();
      })
      .then(function (html) {
        takeOver(new DOMParser().parseFromString(html, "text/html"));
      })
      .catch(function (error) {
        console.warn("Could not refresh the service tables:", error);
      })
      .then(function () {
        refreshing = false;
      });
  }

  setInterval(function () {
    if (!document.hidden) {
      refresh();
    }
  }, REFRESH_INTERVAL_MS);
  document.addEventListener("visibilitychange", function () {
    if (!document.hidden) {
      refresh();
    }
  });
})();
