(() => {
    const panel = document.getElementById("video-upload");
    const fileInput = document.getElementById("video-file");
    const upload = document.getElementById("send-video");
    const cancel = document.getElementById("cancel-video");
    const refreshList = document.getElementById("refresh-video-list");
    const progress = document.getElementById("video-progress");
    const status = document.getElementById("video-status");
    const results = document.getElementById("video-results");
    const videoVolume = document.getElementById("video-volume");
    const volumeValue = document.getElementById("video-volume-value");
    const imageLimit = Number(panel.dataset.imageLimit);
    const maxFiles = Number(panel.dataset.maxFiles);
    const attemptKey = "video-attempts:" + panel.dataset.page;
    const librarySections = ["video-file-info", "video-storage-info", "video-playback", "video-library"];
    let attempts = new Map();
    let request = null;
    let batch = null;
    let busy = false;
    let libraryDirty = false;
    let controls = [];

    try {
        attempts = new Map(JSON.parse(sessionStorage.getItem(attemptKey) || "[]"));
    } catch (blocked) { /* The same page can still retry with its in-memory upload number. */ }

    function showStatus(message, error) {
        status.hidden = !message;
        status.textContent = message;
        status.classList.toggle("error", !!error);
    }

    function saveAttempts() {
        while (attempts.size > maxFiles * 2) attempts.delete(attempts.keys().next().value);
        try { sessionStorage.setItem(attemptKey, JSON.stringify(Array.from(attempts))); }
        catch (blocked) { /* Retries still work while this page stays open. */ }
    }

    function playlistChoices() {
        return Array.from(document.querySelectorAll('#video-playlist input[name="clip"]'));
    }

    function initPlaylist(changes) {
        const choices = playlistChoices();
        const tally = document.getElementById("video-selected");
        const draft = document.getElementById("video-selection-draft");
        if (!choices.length) return;
        const refresh = () => {
            tally.textContent = "已选 " + choices.filter(box => box.checked).length + " 条";
            draft.hidden = !choices.some(box => box.checked !== box.defaultChecked);
        };
        choices.forEach(box => {
            if (changes.has(box.value)) box.checked = changes.get(box.value);
            box.addEventListener("change", refresh);
        });
        const all = document.getElementById("select-all-videos");
        const clear = document.getElementById("clear-videos");
        [all, clear].forEach(button => {
            button.addEventListener("click", () => {
                choices.forEach(box => { box.checked = button === all; });
                refresh();
            });
            button.hidden = false;
        });
        document.querySelectorAll("[data-remove-title]").forEach(button => {
            button.addEventListener("click", event => {
                const warning = draft.hidden ? "" : "\n当前勾选还没保存。要保留选择，请取消并先保存轮播列表。";
                if (!window.confirm("从电视删除「" + button.dataset.removeTitle + "」？" + warning)) event.preventDefault();
            });
            button.hidden = false;
        });
        refresh();
    }

    function refreshLibrary(done) {
        const xhr = new XMLHttpRequest();
        xhr.open("GET", panel.dataset.page);
        xhr.responseType = "document";
        xhr.timeout = 8000;
        xhr.onload = () => {
            const incoming = xhr.response;
            const sections = xhr.status === 200 && incoming &&
                librarySections.map(id => incoming.getElementById(id));
            if (!sections || sections.some(section => !section)) {
                done(false);
                return;
            }
            const changes = new Map();
            playlistChoices().forEach(box => {
                if (box.checked !== box.defaultChecked) changes.set(box.value, box.checked);
            });
            librarySections.forEach((id, index) => {
                const current = document.getElementById(id);
                current.parentNode.replaceChild(document.importNode(sections[index], true), current);
            });
            initPlaylist(changes);
            libraryDirty = false;
            done(true);
        };
        xhr.onerror = xhr.ontimeout = () => done(false);
        xhr.send();
    }

    function setBusy(locked) {
        busy = locked;
        fileInput.disabled = locked;
        refreshList.disabled = locked;
        if (locked) {
            controls = Array.from(document.querySelectorAll("form button, form input:not([type=hidden])"),
                element => ({ element, disabled: element.disabled }));
            controls.forEach(({ element }) => { element.disabled = true; });
            document.getElementById("choose-playback-recipes").setAttribute("aria-disabled", "true");
        } else {
            controls.forEach(({ element, disabled }) => { element.disabled = disabled; });
            controls = [];
            document.getElementById("choose-playback-recipes").removeAttribute("aria-disabled");
        }
        upload.disabled = locked || !fileInput.files.length;
        upload.textContent = batch ? "继续上传" : "上传到电视";
    }

    function settle(complete, message, error) {
        request = null;
        progress.hidden = true;
        cancel.hidden = true;
        const summary = "已保存 " + batch.saved + " 条，未保存 " + batch.rejected + " 条。";
        if (complete) {
            batch = null;
            fileInput.value = "";
        }
        const showResult = refreshed => {
            refreshList.hidden = refreshed;
            setBusy(false);
            const refreshHint = refreshed ? "" : "视频列表刷新失败，请稍后点「刷新轮播列表」。";
            showStatus(summary + message + refreshHint, error || !refreshed);
        };
        if (libraryDirty) {
            showStatus(summary + "正在更新轮播列表…", error);
            refreshLibrary(showResult);
        } else {
            showResult(true);
        }
    }

    function record(entry, reason) {
        const item = document.createElement("li");
        if (reason) {
            item.textContent = "未保存「" + entry.file.name + "」。" + reason;
            item.className = "error";
            batch.rejected++;
        } else {
            item.textContent = "已保存「" + entry.file.name + "」。";
            batch.saved++;
            libraryDirty = true;
        }
        results.hidden = false;
        results.appendChild(item);
        if (entry.id && attempts.get(entry.key) === entry.id) {
            attempts.delete(entry.key);
            saveAttempts();
        }
        batch.next++;
    }

    function sendNext() {
        while (batch.next < batch.entries.length) {
            const entry = batch.entries[batch.next];
            if (entry.file.size === 0) {
                record(entry, "请选择一个非空文件。");
            } else if (entry.image && entry.file.size > imageLimit) {
                record(entry, "请选择不超过 " + (imageLimit / (1024 * 1024)) + " MB 的图片。");
            } else {
                break;
            }
        }
        if (batch.next === batch.entries.length) {
            settle(true, "", batch.rejected > 0);
            return;
        }
        const entry = batch.entries[batch.next];
        const priorId = attempts.get(entry.key);
        if (!entry.id) {
            entry.attempted = typeof priorId === "string" && /^[a-f0-9]{32}$/.test(priorId);
            entry.id = entry.attempted ? priorId : Array.from(
                window.crypto.getRandomValues(new Uint8Array(16)),
                byte => (byte + 256).toString(16).slice(1)).join("");
        }
        send(entry, entry.attempted);
    }

    function send(entry, checkOnly) {
        const label = "第 " + (batch.next + 1) + " / " + batch.entries.length + " 条";
        const xhr = new XMLHttpRequest();
        request = xhr;
        progress.value = 0;
        progress.hidden = checkOnly;
        cancel.hidden = false;
        showStatus(label + (checkOnly ? "，正在确认是否已保存…" : "，正在上传…"));

        if (!checkOnly) {
            xhr.upload.onprogress = event => {
                if (event.lengthComputable && event.total > 0) {
                    progress.value = Math.floor(event.loaded * 100 / event.total);
                }
            };
            xhr.upload.onload = () => {
                progress.hidden = true;
                showStatus(label + (entry.image ? "，电视正在检查图片…" : "，电视正在转换视频，请保持此页面打开…"));
            };
        }
        xhr.onload = () => {
            const plain = (xhr.getResponseHeader("Content-Type") || "").startsWith("text/plain");
            if (xhr.status === 200 && plain) {
                record(entry, "");
                sendNext();
            } else if (checkOnly && xhr.status === 404) {
                send(entry, false);
            } else if (!checkOnly && xhr.status === 400 && plain) {
                record(entry, xhr.responseText || "电视无法接收这个文件。");
                sendNext();
            } else {
                const reason = plain && xhr.responseText ? xhr.responseText : "暂时无法连接电视，请稍后继续上传。";
                settle(false, reason, true);
            }
        };
        xhr.onerror = () => settle(false, "连接中断。重连后点「继续上传」，会先确认这个文件是否已保存。", true);
        xhr.ontimeout = () => settle(false, "连接超时。请稍后点「继续上传」。", true);
        xhr.onabort = () => settle(false, "上传已暂停，可以继续上传剩余文件。", false);
        xhr.open(checkOnly ? "GET" : "POST", panel.dataset.url);
        xhr.timeout = checkOnly ? 8000 : 0;
        xhr.setRequestHeader("X-Market-Video", "1");
        xhr.setRequestHeader("X-Market-Upload-Id", entry.id);
        if (checkOnly) {
            xhr.send();
        } else {
            entry.attempted = true;
            attempts.set(entry.key, entry.id);
            saveAttempts();
            xhr.setRequestHeader("Content-Type", "application/octet-stream");
            xhr.setRequestHeader("X-Video-Name", encodeURIComponent(entry.file.name));
            xhr.send(entry.file);
        }
    }

    fileInput.addEventListener("change", () => {
        batch = null;
        upload.textContent = "上传到电视";
        upload.disabled = !fileInput.files.length;
        results.textContent = "";
        results.hidden = true;
        showStatus("");
    });
    videoVolume.addEventListener("input", () => { volumeValue.value = videoVolume.value + "%"; });

    upload.addEventListener("click", () => {
        if (busy || !fileInput.files.length) return;
        if (!batch) {
            if (fileInput.files.length > maxFiles) {
                showStatus("一次最多选 " + maxFiles + " 个文件，请减少选择后再上传。", true);
                return;
            }
            const entries = Array.from(fileInput.files, file => ({
                file,
                image: file.type.startsWith("image/") || /\.(jpe?g|png|webp|heic|heif|avif|gif|bmp)$/i.test(file.name),
                key: JSON.stringify([file.name, file.size, file.lastModified])
            }));
            batch = { entries, next: 0, saved: 0, rejected: 0 };
        }
        setBusy(true);
        sendNext();
    });

    cancel.addEventListener("click", () => {
        if (request) request.abort();
    });
    refreshList.addEventListener("click", () => {
        if (busy) return;
        const message = status.textContent;
        setBusy(true);
        refreshLibrary(success => {
            refreshList.hidden = success;
            setBusy(false);
            showStatus(success ? "轮播列表已刷新。" : message, !success);
        });
    });
    document.addEventListener("submit", event => {
        const form = event.target;
        if (libraryDirty && (form.id === "video-playlist" || form.id === "remove-video")) {
            event.preventDefault();
            refreshList.hidden = false;
            showStatus("请先点「刷新轮播列表」，当前勾选会保留。", true);
        }
    });
    document.getElementById("video-playback").parentNode.addEventListener("click", event => {
        const link = document.getElementById("choose-playback-recipes");
        if (busy && link.contains(event.target)) event.preventDefault();
    });

    initPlaylist(new Map());
    fileInput.hidden = false;
    upload.hidden = false;
    document.getElementById("editor-compatibility").hidden = true;
})();
