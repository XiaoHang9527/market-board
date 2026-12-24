(() => {
    const panel = document.getElementById("video-upload");
    const fileInput = document.getElementById("video-file");
    const quality = document.getElementById("video-quality");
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
    let checkRequest = null;
    let checkTimer = null;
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
        quality.disabled = locked || !!batch;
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
        const entry = batch && batch.entries[batch.next];
        upload.textContent = entry ? (entry.cancelPending ? "重试取消" : "查询进度或重试") : "上传到电视";
    }

    function settle(complete, message, error) {
        stopRequests();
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
            entry.id = entry.attempted ? priorId : newUploadId();
        }
        if (entry.cancelPending) check(entry, "cancel", "DELETE");
        else if (entry.attempted) check(entry, "resume");
        else postFile(entry, false);
    }

    function uploadRequest(method, id) {
        const xhr = new XMLHttpRequest();
        xhr.open(method, panel.dataset.url);
        xhr.setRequestHeader("X-Market-Video", "1");
        xhr.setRequestHeader("X-Market-Upload-Id", id);
        return xhr;
    }

    function stopRequests() {
        clearTimeout(checkTimer);
        checkTimer = null;
        const transfers = [request, checkRequest];
        request = null;
        checkRequest = null;
        transfers.forEach(xhr => { if (xhr) xhr.abort(); });
    }

    function label() {
        return "第 " + (batch.next + 1) + " / " + batch.entries.length + " 条";
    }

    function finishEntry(entry, reason) {
        stopRequests();
        record(entry, reason);
        sendNext();
    }

    function finishCancellation(entry, saved) {
        record(entry, saved ? "" : "已取消。");
        settle(true, saved ? "这条已入库，后续上传已取消。" : "本次上传已取消。", false);
    }

    function scheduleCheck(entry, mode) {
        checkTimer = setTimeout(() => check(entry, mode), 1500);
    }

    function check(entry, mode, method = "GET") {
        const xhr = uploadRequest(method, entry.id);
        checkRequest = xhr;
        xhr.timeout = 8000;
        if (method === "DELETE") progress.hidden = true;
        cancel.hidden = mode === "cancel";
        if (method === "DELETE") {
            showStatus(label() + "，正在请求电视取消…");
        } else if (mode === "resume" && !checkTimer) {
            showStatus(label() + "，正在查询电视接收状态…");
        }

        function disconnected() {
            if (checkRequest !== xhr) return;
            checkRequest = null;
            progress.hidden = true;
            if (mode === "observe") {
                showStatus(label() + "，暂时无法确认电视处理状态，仍在等待本次上传回执。");
                scheduleCheck(entry, mode);
            } else if (mode === "cancel") {
                settle(false, "电视尚未确认取消，请恢复连接后点「重试取消」。", true);
            } else {
                settle(false, "暂时连不上电视。重试时会先查询状态，未收全的文件需要从头重传。", true);
            }
        }

        xhr.onload = () => {
            if (checkRequest !== xhr) return;
            const state = xhr.getResponseHeader("X-Market-Upload-State");
            if (state === "SAVED" || (!state && xhr.status === 200 && xhr.responseText === "文件已保存到电视。")) {
                if (mode === "cancel") finishCancellation(entry, true);
                else finishEntry(entry, "");
            } else if (state === "FAILED") {
                finishEntry(entry, xhr.responseText || "电视处理失败，请重新选择文件。");
            } else if (state === "CANCELLED" && mode !== "resume") {
                finishCancellation(entry, false);
            } else if (state === "SENDING" || state === "PROCESSING" || state === "CANCELLING") {
                let activity = "电视正在接收原片…";
                progress.hidden = true;
                if (state === "PROCESSING") {
                    activity = xhr.responseText || "电视正在处理文件…";
                    const percent = xhr.getResponseHeader("X-Market-Conversion-Percent");
                    if (/^[0-9]{1,2}$/.test(percent)) {
                        progress.value = Number(percent);
                        progress.hidden = false;
                    }
                }
                if (state === "CANCELLING") activity = "电视正在停止并清理临时文件…";
                showStatus(label() + "，" + activity);
                scheduleCheck(entry, mode);
            } else if (mode === "resume" && (xhr.status === 404 || state === "CANCELLED")) {
                if (state === "CANCELLED") entry.id = newUploadId();
                if (state !== "CANCELLED" && !window.confirm("电视没有保存这份文件，可能未收全或处理记录已过期。重新发送？")) {
                    settle(false, "已暂停，可稍后重试。", false);
                    return;
                }
                postFile(entry, true);
            } else {
                disconnected();
            }
        };
        xhr.onerror = xhr.ontimeout = disconnected;
        xhr.send();
    }

    function postFile(entry, resend) {
        const xhr = uploadRequest("POST", entry.id);
        request = xhr;
        progress.value = 0;
        progress.hidden = false;
        cancel.hidden = false;
        let sent = false;
        showStatus(label() + (resend ? "，正在重新发送…" : "，正在上传原片…"));
        xhr.upload.onprogress = event => {
            if (request === xhr && event.lengthComputable && event.total > 0) {
                progress.value = Math.floor(event.loaded * 100 / event.total);
            }
        };
        xhr.upload.onload = () => {
            if (request !== xhr) return;
            sent = true;
            progress.hidden = true;
            showStatus(label() + "，手机已发送，正在确认电视处理状态…");
            check(entry, "observe");
        };
        xhr.onload = () => {
            if (request !== xhr) return;
            const plain = (xhr.getResponseHeader("Content-Type") || "").startsWith("text/plain");
            if (xhr.status === 200 && plain) {
                finishEntry(entry, "");
            } else if (xhr.getResponseHeader("X-Market-Upload-State") === "CANCELLED") {
                finishCancellation(entry, false);
            } else if (xhr.status === 400 && plain) {
                finishEntry(entry, xhr.responseText || "电视无法接收这个文件。");
            } else {
                const reason = plain && xhr.responseText ? xhr.responseText : "电视没有返回此次上传的结果。";
                settle(false, reason + "可以查询进度或重试。", true);
            }
        };
        xhr.onerror = () => {
            if (request !== xhr) return;
            if (sent) {
                // A long conversion may outlive the POST connection. Query the same ID before retrying.
                stopRequests();
                check(entry, "resume");
            } else {
                settle(false, "连接中断。可以查询进度或重试，未收全的文件需要从头重传。", true);
            }
        };
        entry.attempted = true;
        attempts.set(entry.key, entry.id);
        saveAttempts();
        xhr.setRequestHeader("Content-Type", "application/octet-stream");
        if (entry.smooth) xhr.setRequestHeader("X-Market-Video-Quality", "smooth");
        xhr.setRequestHeader("X-Video-Name", encodeURIComponent(entry.file.name));
        xhr.send(entry.file);
    }

    function newUploadId() {
        return Array.from(window.crypto.getRandomValues(new Uint8Array(16)),
            byte => (byte + 256).toString(16).slice(1)).join("");
    }


    fileInput.addEventListener("change", () => {
        batch = null;
        quality.disabled = false;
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
            const entries = Array.from(fileInput.files, file => {
                const image = file.type.startsWith("image/") || /\.(jpe?g|png|webp|heic|heif|avif|gif|bmp)$/i.test(file.name);
                const smooth = !image && quality.value === "smooth";
                const key = JSON.stringify([file.name, file.size, file.lastModified]) + (smooth ? ":smooth" : "");
                return { file, image, smooth, key };
            });
            batch = { entries, next: 0, saved: 0, rejected: 0 };
        }
        setBusy(true);
        sendNext();
    });

    cancel.addEventListener("click", () => {
        const entry = batch && batch.entries[batch.next];
        if (!busy || !entry || !entry.id || entry.cancelPending) return;
        entry.cancelPending = true;
        stopRequests();
        check(entry, "cancel", "DELETE");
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
