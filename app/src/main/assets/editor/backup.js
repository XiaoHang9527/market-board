(() => {
    "use strict";
    const panel = document.getElementById("migration-restore");
    if (!panel) return;
    const file = document.getElementById("migration-file");
    const button = document.getElementById("migration-send");
    const status = document.getElementById("migration-status");
    const progress = document.getElementById("migration-progress");
    panel.hidden = false;
    file.addEventListener("change", () => { button.disabled = !file.files.length; });

    button.addEventListener("click", async () => {
        const archive = file.files[0];
        if (!archive) return;
        if (archive.size <= 0 || archive.size > Number(panel.dataset.limit)) {
            status.textContent = "备份文件为空或太大，请选择菜牌生成的完整备份 ZIP。";
            return;
        }
        if (!window.confirm("恢复会替换电视现在的菜价、菜谱、轮播文件和播放设置。确定恢复？")) return;

        button.disabled = true;
        file.disabled = true;
        try {
            const current = await fetch(panel.dataset.url, {cache: "no-store"});
            if (!current.ok || (await current.text()).trim() !== panel.dataset.version) {
                throw new Error("内容已变更，请刷新页面核对后再恢复。");
            }
        } catch (error) {
            status.textContent = "无法确认当前菜价与轮播内容，请刷新页面核对后再恢复。";
            button.disabled = false;
            file.disabled = false;
            return;
        }
        const request = new XMLHttpRequest();
        status.textContent = "正在发送备份，请保持本页打开。";
        progress.value = 0;
        progress.hidden = false;
        request.open("POST", panel.dataset.url);
        request.setRequestHeader("Content-Type", "application/zip");
        request.setRequestHeader("X-Market-Migration", "1");
        request.setRequestHeader("X-Market-Restore-Version", panel.dataset.version);
        request.upload.onprogress = event => {
            if (event.lengthComputable) progress.value = Math.floor(100 * event.loaded / event.total);
        };
        request.upload.onload = () => {
            progress.removeAttribute("value");
            status.textContent = "电视正在核对备份并恢复，请稍等。";
        };

        const finish = (message, saved) => {
            progress.hidden = true;
            status.textContent = message;
            if (saved) file.value = "";
            button.disabled = saved;
            file.disabled = false;
            if (saved) document.getElementById("migration-return").hidden = false;
        };
        request.onload = () => finish(request.responseText || "电视暂时无法恢复这份备份，请刷新后重试。",
            request.status >= 200 && request.status < 300);
        request.onerror = () => finish("连接已中断。请先查看电视上的数据，再决定是否重试。", false);
        request.onabort = request.onerror;
        request.send(archive);
    });
})();
