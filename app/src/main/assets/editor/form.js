(() => {
    const draftKey = "market-board-draft:" + location.pathname.replace(/\/saved$/, "");
    const staleKey = draftKey + ":stale";
    const compatibility = document.getElementById("editor-compatibility");

    // 恢复操作需要确认，避免误触覆盖电视的数据。
    document.addEventListener("submit", event => {
        const form = event.target;
        if (!form || !form.dataset || !form.dataset.confirm) return;
        if (!window.confirm(form.dataset.confirm)) event.preventDefault();
    }, true);

    function readDraft(key) {
        try {
            return JSON.parse(localStorage.getItem(key));
        } catch (error) {
            return null;
        }
    }

    const receipt = document.getElementById("saved-draft");
    if (receipt) {
        [draftKey, staleKey].forEach(key => {
            const saved = readDraft(key);
            if (saved && saved.id === receipt.dataset.id) {
                try { localStorage.removeItem(key); } catch (error) { /* Storage can be disabled. */ }
            }
        });
        return;
    }

    const recipeBoxes = Array.from(document.querySelectorAll("[data-recipe]"));
    const selectRecipes = document.getElementById("select-recipes");
    const clearRecipes = document.getElementById("clear-recipes");
    const recipeSelection = document.getElementById("recipe-selection");
    const recipeSummary = document.getElementById("recipes-summary");
    const playback = document.getElementById("recipe-playback");
    if (playback) {
        syncRecipes();
        bindRecipeControls(playback);
        if (compatibility) compatibility.hidden = true;
        return;
    }

    const editor = document.getElementById("editor");
    if (!editor) return;
    const rows = document.getElementById("rows");
    const add = document.getElementById("add-row");
    const find = document.getElementById("find-row");
    const restockAll = document.getElementById("restock-all");
    const itemCount = document.getElementById("item-count");
    const saveState = document.getElementById("save-state");
    const template = document.getElementById("new-row");
    const nameOptions = document.getElementById("name-options");
    if (!template.content || !nameOptions.content) return;
    const catalog = Array.from(new Set(Array.from(nameOptions.content.querySelectorAll("option"),
        option => option.value)));
    const picker = document.getElementById("name-picker");
    const pickerTitle = document.getElementById("picker-title");
    const pickerClose = document.getElementById("picker-close");
    const pickerSearch = document.getElementById("picker-search");
    const pickerResults = document.getElementById("picker-results");
    const pickerManual = document.getElementById("picker-manual");

    const limit = Number(editor.dataset.maxItems);
    const featuredLimit = Number(editor.dataset.maxFeatured);
    const featuredWarning = document.getElementById("featured-warning");
    const connectionNotice = document.getElementById("connection-notice");
    const draftNotice = document.getElementById("draft-notice");
    const revision = editor.elements.namedItem("revision").value;
    const draftId = editor.elements.namedItem("draftId");
    const loadedDraft = readDraft(draftKey);
    const currentRows = draftRows();
    const currentStock = new Map(currentRows.map(item => [item.name, item.stock]));
    const baseline = sameVersion(loadedDraft) && Array.isArray(loadedDraft.baseline)
        ? priceDraftRows(loadedDraft.baseline) : currentRows;
    const baselineRecipes = sameVersion(loadedDraft) && Array.isArray(loadedDraft.baselineRecipes)
        ? loadedDraft.baselineRecipes : selectedRecipes();
    let connected = true;
    let connectionFailures = 0;
    let checking = false;
    let draftStored = false;
    let draftTimer = null;
    let writtenId = "";
    let pickerMode = "";
    let pickerRow = null;
    let pickerOpener = null;

    function nameField(row) {
        return row.querySelector('[data-field="name"]');
    }

    function rowName(row) {
        return trimField(nameField(row).value);
    }

    function focusRow(row, field) {
        row.scrollIntoView({ block: "center" });
        row.querySelector('[data-field="' + field + '"]').focus();
    }

    function openPicker(mode, opener, row) {
        pickerMode = mode;
        pickerRow = row || null;
        pickerOpener = opener;
        pickerTitle.textContent = mode === "find" ? "找菜改价" : mode === "add" ? "新增菜品" : "重新选菜名";
        pickerClose.textContent = mode === "find" ? "关闭" : "取消";
        pickerManual.hidden = mode === "find";
        pickerSearch.value = "";
        renderPicker();
        fitPicker();
        picker.hidden = false;
        document.body.classList.add("picker-open");
        pickerTitle.focus();
    }

    function fitPicker() {
        const viewport = window.visualViewport;
        if (!viewport) return;
        picker.style.setProperty("--picker-height", viewport.height + "px");
        picker.style.setProperty("--picker-top", viewport.offsetTop + "px");
    }

    function closePicker(restoreFocus) {
        picker.hidden = true;
        document.body.classList.remove("picker-open");
        if (restoreFocus) pickerOpener.focus();
        pickerOpener = null;
        pickerRow = null;
    }

    function chooseName(name) {
        const row = pickerRow || template.content.firstElementChild.cloneNode(true);
        if (!pickerRow) {
            if (rows.children.length >= limit) {
                closePicker(true);
                return;
            }
            rows.appendChild(row);
        }
        if (name) nameField(row).value = name;
        closePicker(false);
        updateRows();
        scheduleDraft();
        focusRow(row, name ? "price" : "name");
    }

    function pickerChoice(name, caption, choose) {
        const button = document.createElement("button");
        button.type = "button";
        button.className = "picker-choice";
        button.textContent = name;
        if (caption) {
            const detail = document.createElement("small");
            detail.textContent = caption;
            button.appendChild(detail);
        }
        button.addEventListener("click", choose);
        return button;
    }

    function pickerGrid() {
        const grid = document.createElement("div");
        grid.className = "picker-grid";
        return grid;
    }

    function renderPicker() {
        const term = trimField(pickerSearch.value).toLowerCase();
        const matches = name => name.toLowerCase().includes(term);
        const inUse = new Map();
        Array.from(rows.children).forEach(row => {
            const name = rowName(row);
            if (row !== pickerRow && name && !inUse.has(name)) inUse.set(name, row);
        });
        pickerResults.textContent = "";
        const choices = pickerGrid();
        if (pickerMode !== "find") {
            catalog.filter(name => matches(name) && !inUse.has(name)).forEach(name => {
                choices.appendChild(pickerChoice(name, "", () => chooseName(name)));
            });
        }
        const existing = pickerGrid();
        inUse.forEach((row, name) => {
            if (!matches(name)) return;
            const caption = pickerMode === "find" ? "" : "已添加 · 去改价";
            existing.appendChild(pickerChoice(name, caption, () => {
                closePicker(false);
                focusRow(row, "price");
            }));
        });
        if (choices.children.length) pickerResults.appendChild(choices);
        if (existing.children.length && pickerMode === "find") {
            pickerResults.appendChild(existing);
        } else if (existing.children.length) {
            const used = document.createElement("details");
            used.className = "picker-used";
            used.open = !!term || !choices.children.length;
            const summary = document.createElement("summary");
            summary.textContent = "已添加的菜（" + existing.children.length + " 样）";
            used.appendChild(summary);
            used.appendChild(existing);
            pickerResults.insertBefore(used, pickerResults.firstChild);
        }
        if (!pickerResults.children.length) {
            const message = document.createElement("p");
            message.textContent = pickerMode === "find" ? "没找到这道菜。"
                : "没找到这道菜，可以自己输入菜名。";
            pickerResults.appendChild(message);
        }
        pickerResults.scrollTop = 0;
    }

    function trimField(value) {
        // Use the same surrounding whitespace rules as Java String.trim().
        return value.replace(/^[\u0000-\u0020]+|[\u0000-\u0020]+$/g, "");
    }

    function normalizedPrice(value) {
        return trimField(value).replace(/[０-９．]/g,
            character => String.fromCharCode(character.charCodeAt(0) - 0xfee0));
    }

    function rowHasEntry(row) {
        return ["name", "price"].some(key =>
            trimField(row.querySelector('[data-field="' + key + '"]').value))
            || !!row.querySelector('input[type="checkbox"]:checked');
    }

    function showFieldError(field, warning, message) {
        if (warning.textContent !== message) warning.textContent = message;
        warning.hidden = !message;
        field.setCustomValidity(message);
        if (message) {
            field.setAttribute("aria-invalid", "true");
            field.setAttribute("aria-describedby", warning.id);
        } else {
            field.removeAttribute("aria-invalid");
            field.removeAttribute("aria-describedby");
        }
    }

    function syncNames() {
        const positionsByName = new Map();
        const fields = Array.from(rows.children, row => {
            const field = nameField(row);
            const name = trimField(field.value);
            return { row, field, name };
        });
        fields.forEach(({ name }, index) => {
            if (!name) return;
            if (!positionsByName.has(name)) positionsByName.set(name, []);
            positionsByName.get(name).push(index);
        });
        fields.forEach(({ row, field, name }, index) => {
            const positions = positionsByName.get(name) || [];
            const duplicate = positions.length > 1;
            const otherRow = positions[0] === index ? positions[1] : positions[0];
            const message = duplicate ? "第 " + (otherRow + 1) + " 样已写了「" + name + "」，请换个菜名。"
                : !name && rowHasEntry(row) ? "请填写菜名" : "";
            showFieldError(field, row.querySelector(".name-error"), message);
        });
        itemCount.textContent = fields.filter(({ name }) => name).length + " 样菜";
    }

    function syncPrice(row) {
        const field = row.querySelector('[data-field="price"]');
        const price = normalizedPrice(field.value);
        const message = !price && rowHasEntry(row) ? "请填写价格"
            : price && !/^(0|[1-9][0-9]{0,2})(\.[0-9]{1,2})?$/.test(price)
                ? "请输入 0 至 999.99，最多两位小数" : "";
        showFieldError(field, row.querySelector(".price-error"), message);
    }

    function updateRows() {
        Array.from(rows.children).forEach((row, index) => {
            row.querySelectorAll("[data-field]").forEach(field => {
                field.name = field.dataset.field + index;
            });
            row.querySelector(".name-error").id = "name-error-" + index;
            row.querySelector(".price-error").id = "price-error-" + index;
            syncPrice(row);
            const remove = row.querySelector(".remove");
            remove.hidden = rows.children.length === 1;
            row.querySelector(".choose-name").hidden = false;
        });
        add.disabled = rows.children.length >= limit;
        add.textContent = add.disabled ? "已满 " + limit + " 样" : "＋ 新增菜品";
        syncNames();
        syncFlags();
        syncRecipes();
    }

    function syncFlags() {
        const selected = Array.from(rows.querySelectorAll('[data-field="featured"]'));
        const message = "最多把 " + featuredLimit + " 样菜置顶，请取消多选的菜。";
        const count = selected.filter(field => field.checked).length;
        selected.forEach(field => {
            field.setCustomValidity(field.checked && count > featuredLimit ? message : "");
        });
        featuredWarning.textContent = count > featuredLimit ? message : "";
        featuredWarning.hidden = count <= featuredLimit;
        if (restockAll) {
            const fields = Array.from(rows.querySelectorAll('[data-field="stock"]'));
            fields.forEach(field => field.classList.toggle("is-sold-out", field.value === "sold-out"));
            restockAll.hidden = !fields.some(field => field.value === "sold-out");
        }
    }

    function selectedRecipes() {
        return recipeBoxes.filter(box => box.checked).map(box => box.dataset.recipeName);
    }

    function syncRecipes() {
        const count = selectedRecipes().length;
        recipeBoxes.forEach(box => {
            box.closest(".recipe").classList.toggle("selected", box.checked);
        });
        const label = count ? "已选 " + count + " 道" : "自动推荐";
        recipeSelection.textContent = label;
        if (recipeSummary) recipeSummary.textContent = "今日菜谱 · " + label;
        selectRecipes.disabled = count === recipeBoxes.length;
        clearRecipes.disabled = count === 0;
    }

    function bindRecipeControls(container, onChange) {
        function refresh() {
            syncRecipes();
            if (onChange) onChange();
        }
        container.addEventListener("change", event => {
            if (event.target.matches("[data-recipe]")) refresh();
        });
        [selectRecipes, clearRecipes].forEach(button => {
            button.addEventListener("click", () => {
                recipeBoxes.forEach(box => { box.checked = button === selectRecipes; });
                refresh();
            });
            button.hidden = false;
        });
    }

    function draftRows() {
        return Array.from(rows.children, row => {
            const values = {};
            row.querySelectorAll("[data-field]").forEach(field => {
                values[field.dataset.field] = field.type === "checkbox" ? field.checked : field.value;
            });
            return values;
        });
    }

    function sameVersion(draft) {
        return draft && draft.revision === revision;
    }

    function priceDraftRows(values) {
        return values.map(value => {
            const item = value || {};
            // Drafts from older versions inherit the currently displayed availability.
            const stock = item.stock || currentStock.get(item.name) || "available";
            return { name: item.name, price: item.price, unit: item.unit, stock, featured: !!item.featured };
        });
    }

    function validDraft(draft) {
        return draft && Array.isArray(draft.rows) && draft.rows.length > 0 && draft.rows.length <= limit;
    }

    function rememberDraft() {
        clearTimeout(draftTimer);
        draftTimer = null;
        draftId.value = "";
        const values = draftRows();
        const recipes = selectedRecipes();
        const dirty = JSON.stringify(values) !== JSON.stringify(baseline)
            || JSON.stringify(recipes) !== JSON.stringify(baselineRecipes);
        showSaveState(dirty ? "有改动。请点「保存到电视」。" : "");
        try {
            const existing = readDraft(draftKey);
            if (!dirty) {
                if (writtenId && existing && existing.id === writtenId) localStorage.removeItem(draftKey);
                draftStored = false;
                return;
            }
            if (validDraft(existing) && !sameVersion(existing)) {
                localStorage.setItem(staleKey, JSON.stringify(existing));
                showStaleDraft(existing);
            }
            const id = Date.now().toString(36) + "-" + Math.random().toString(36).slice(2);
            localStorage.setItem(draftKey, JSON.stringify({
                id, revision, rows: values, recipes, baseline, baselineRecipes
            }));
            writtenId = id;
            draftId.value = id;
            draftStored = true;
        } catch (error) {
            draftStored = false;
            if (dirty) showSaveState("手机无法保留草稿，请点「保存到电视」。", true);
        }
    }

    function showSaveState(message, error) {
        saveState.textContent = message;
        saveState.hidden = !message;
        saveState.classList.toggle("error", !!error);
    }

    function scheduleDraft() {
        clearTimeout(draftTimer);
        draftTimer = setTimeout(rememberDraft, 300);
    }

    function draftText(draft) {
        const describe = item => {
            const name = item.name || "未填写菜名";
            const price = item.price ? item.price + " 元/" + item.unit : "未填写价格";
            const stock = item.stock === "sold-out" ? "  售罄" : item.stock === "available" ? "  在售" : "";
            return name + "  " + price + stock + (item.featured ? "  置顶" : "");
        };
        const items = draft.rows.filter(Boolean);
        if (!Array.isArray(draft.baseline)) return items.map(describe).join("\n");

        const original = new Map(draft.baseline.filter(Boolean).map(item => [item.name, item]));
        const names = new Set(items.map(item => item.name));
        const changes = items.filter(item => {
            const old = original.get(item.name);
            return !old || item.price !== old.price || item.unit !== old.unit
                || !!item.featured !== !!old.featured || (item.stock && old.stock && item.stock !== old.stock);
        }).map(describe);
        draft.baseline.filter(item => item && !names.has(item.name))
            .forEach(item => changes.push("拟移除  " + (item.name || "未填写菜名")));
        if (Array.isArray(draft.recipes)) {
            const recipeNames = draft.recipes.join("、");
            const oldRecipes = Array.isArray(draft.baselineRecipes)
                ? draft.baselineRecipes.join("、") : "";
            if (recipeNames !== oldRecipes) {
                changes.push("菜谱：" + (recipeNames || "改为自动推荐"));
            }
        }
        return changes.join("\n");
    }

    function showStaleDraft(draft) {
        const panel = document.getElementById("stale-draft");
        const field = document.getElementById("stale-draft-text");
        const contents = validDraft(draft) ? draftText(draft) : "";
        panel.hidden = !contents;
        field.value = contents;
    }

    function offerDraft() {
        const draft = loadedDraft;
        let archived = readDraft(staleKey);
        if (validDraft(draft) && !sameVersion(draft)) {
            archived = draft;
            try {
                localStorage.setItem(staleKey, JSON.stringify(draft));
                localStorage.removeItem(draftKey);
            } catch (error) { /* Keep the original if it cannot be archived. */ }
        }
        showStaleDraft(archived);
        if (!validDraft(draft) || !sameVersion(draft)) return;
        const recipesUnchanged = JSON.stringify(draft.recipes || [])
            === JSON.stringify(selectedRecipes());
        if (JSON.stringify(priceDraftRows(draft.rows)) === JSON.stringify(draftRows()) && recipesUnchanged) return;
        draftNotice.hidden = false;
        document.getElementById("restore-draft").addEventListener("click", () => {
            rows.textContent = "";
            priceDraftRows(draft.rows).forEach(values => {
                const row = template.content.firstElementChild.cloneNode(true);
                row.querySelectorAll("[data-field]").forEach(field => {
                    const value = values && values[field.dataset.field];
                    if (field.type === "checkbox") {
                        field.checked = value === true;
                    } else if (typeof value === "string") {
                        field.value = value;
                    }
                });
                rows.appendChild(row);
            });
            const chosen = Array.isArray(draft.recipes) ? draft.recipes : [];
            recipeBoxes.forEach(box => {
                box.checked = chosen.includes(box.dataset.recipeName);
            });
            draftNotice.hidden = true;
            updateRows();
            rememberDraft();
        });
    }

    function showConnection(available) {
        if (available && !connected && saveState.textContent === "暂时连不上电视，还没保存。") {
            showSaveState("电视已连上，可以继续。");
        }
        connected = available;
        connectionNotice.hidden = available;
        connectionNotice.textContent = available ? "" :
            "电视暂时连不上。请打开电视上的菜牌，并检查手机和电视是否在同一局域网。"
            + (draftStored ? " 本机已保留未保存改动。" : "");
    }

    function noteConnection(available) {
        connectionFailures = available ? 0 : connectionFailures + 1;
        if (available || connectionFailures >= 2) showConnection(available);
    }

    async function checkConnection() {
        if (checking || document.hidden || typeof fetch !== "function") return;
        checking = true;
        const controller = typeof AbortController === "function" ? new AbortController() : null;
        const timeout = controller ? setTimeout(() => controller.abort(), 3000) : null;
        try {
            const response = await fetch(editor.getAttribute("action") + "/status", {
                cache: "no-store", signal: controller ? controller.signal : undefined
            });
            noteConnection(response.ok && await response.text() === "online");
        } catch (error) {
            noteConnection(false);
        } finally {
            clearTimeout(timeout);
            checking = false;
        }
    }

    add.addEventListener("click", () => openPicker("add", add));
    find.addEventListener("click", () => openPicker("find", find));
    pickerClose.addEventListener("click", () => closePicker(true));
    pickerManual.addEventListener("click", () => chooseName(""));
    pickerSearch.addEventListener("input", renderPicker);
    if (window.visualViewport) {
        window.visualViewport.addEventListener("resize", fitPicker);
        window.visualViewport.addEventListener("scroll", fitPicker);
    }
    picker.addEventListener("keydown", event => {
        if (event.key === "Escape") {
            event.preventDefault();
            closePicker(true);
        }
        if (event.key === "Tab") {
            const controls = Array.from(picker.querySelectorAll("button, input, summary"))
                .filter(control => control.getClientRects().length);
            const first = controls[0];
            const last = controls[controls.length - 1];
            if ((event.shiftKey && (document.activeElement === first || document.activeElement === pickerTitle))
                    || (!event.shiftKey && document.activeElement === last)) {
                event.preventDefault();
                (event.shiftKey ? last : first).focus();
            }
        }
    });
    rows.addEventListener("click", event => {
        const button = event.target.closest("button");
        if (!button) return;
        const row = button.closest("section");
        if (button.classList.contains("choose-name")) {
            openPicker("rename", button, row);
            return;
        }
        if (!button.classList.contains("remove") || rows.children.length === 1) return;
        const name = rowName(row);
        if (name && !window.confirm("移除「" + name + "」？保存后电视上也会移除。")) return;
        row.remove();
        updateRows();
        scheduleDraft();
        add.focus();
    });
    if (restockAll) restockAll.addEventListener("click", () => {
        rows.querySelectorAll('[data-field="stock"]').forEach(field => { field.value = "available"; });
        syncFlags();
        rememberDraft();
        find.focus();
    });
    rows.addEventListener("change", event => {
        const field = event.target;
        if (!field.matches("select[data-field], input[type=checkbox][data-field]")) return;
        syncNames();
        syncPrice(field.closest("section"));
        syncFlags();
        scheduleDraft();
    });
    rows.addEventListener("input", event => {
        if (event.target.matches('input[data-field]:not([type=checkbox])')) {
            syncNames();
            syncPrice(event.target.closest("section"));
            syncFlags();
            scheduleDraft();
        }
    });
    bindRecipeControls(editor, scheduleDraft);
    rows.addEventListener("keydown", event => {
        if (event.key === "Enter" && !event.isComposing
                && event.target.matches('input[data-field]:not([type=checkbox])')) {
            event.preventDefault();
            event.target.blur();
        }
    });
    editor.addEventListener("submit", event => {
        Array.from(rows.children).forEach(row => {
            const field = row.querySelector('[data-field="price"]');
            field.value = normalizedPrice(field.value);
            syncPrice(row);
        });
        syncNames();
        syncFlags();
        rememberDraft();
        const invalid = editor.querySelector(":invalid");
        if (invalid) {
            event.preventDefault();
            const details = invalid.closest("details");
            if (details) details.open = true;
            showSaveState("请先改好标红的内容。", true);
            editor.reportValidity();
            return;
        }
        if (!connected) {
            event.preventDefault();
            showConnection(false);
            showSaveState("暂时连不上电视，还没保存。", true);
            connectionNotice.scrollIntoView({ block: "nearest" });
            checkConnection();
            return;
        }
        if (editor.dataset.firstSave === "true" && !window.confirm("价格都核对好了吗？确认后将在电视上显示。")) {
            event.preventDefault();
        }
    });
    document.getElementById("select-stale").addEventListener("click", () => {
        const field = document.getElementById("stale-draft-text");
        field.focus();
        field.select();
    });
    document.getElementById("discard-stale").addEventListener("click", () => {
        try {
            localStorage.removeItem(staleKey);
            const active = readDraft(draftKey);
            if (validDraft(active) && !sameVersion(active)) localStorage.removeItem(draftKey);
            showStaleDraft(null);
        } catch (error) { /* Leave the draft available if storage cannot be changed. */ }
    });
    const copyMenu = document.getElementById("copy-menu");
    const menuText = document.getElementById("menu-text");
    if (copyMenu && menuText) {
        copyMenu.addEventListener("click", () => {
            menuText.focus();
            menuText.select();
            menuText.setSelectionRange(0, menuText.value.length);
            let copied = false;
            try {
                copied = document.execCommand("copy");
            } catch (error) {
                copied = false;
            }
            copyMenu.textContent = copied ? "已复制" : "请长按选中后复制";
            setTimeout(() => { copyMenu.textContent = "复制文案"; }, 2500);
        });
    }
    updateRows();
    editor.noValidate = true;
    add.hidden = false;
    find.hidden = false;
    offerDraft();
    if (compatibility) compatibility.hidden = true;
    checkConnection();
    setInterval(checkConnection, 5000);
    document.addEventListener("visibilitychange", () => {
        if (document.hidden && draftTimer !== null) rememberDraft();
        checkConnection();
    });
    window.addEventListener("pagehide", () => {
        if (draftTimer !== null) rememberDraft();
    });
})();
