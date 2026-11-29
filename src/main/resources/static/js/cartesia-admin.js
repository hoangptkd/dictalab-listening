(() => {
    "use strict";
    const ui = () => window.DictaLabAdmin;
    const content = () => document.getElementById("admin-cartesia-content");
    const api = (path = "", options = {}) => window.DictaLabListeningBridge.api("/api/admin/cartesia" + path,
        {cache: "no-store", timeoutMs: 25000, ...options});
    const esc = value => ui().esc(value);
    const statuses = {
        enabled: ["Sẵn sàng", "good"],
        disabled: ["Đã tắt", "muted"],
        exhausted: ["Hết hạn mức", "warn"],
        retry_due: ["Đến hạn kiểm tra", "warn"],
        probing: ["Đang kiểm tra", "warn"]
    };
    let generation = 0;

    function leave() {
        generation++;
        content().replaceChildren();
    }

    async function show(message = "") {
        const root = content();
        const request = ++generation;
        root.setAttribute("aria-busy", "true");
        root.innerHTML = '<p role="status">Đang tải nguồn Cartesia…</p>';
        try {
            const data = await api();
            if (request !== generation) return;
            render(root, data);
            if (message) announce(root, message);
        } catch (error) {
            if (request !== generation) return;
            ui().failure(root, error.message, () => show());
            if (message) {
                const status = document.createElement("p");
                status.setAttribute("role", "status");
                status.textContent = `${message} Chưa tải lại được danh sách.`;
                root.prepend(status);
            }
            root.querySelector("[data-retry]").focus();
        } finally {
            if (request === generation) root.setAttribute("aria-busy", "false");
        }
    }

    function announce(root, message) {
        const status = root.querySelector("#cartesia-status");
        status.textContent = message;
        status.focus({preventScroll: true});
    }

    function row(item) {
        const id = esc(item.id);
        const name = esc(item.name);
        const canRestore = item.enabled && ["exhausted", "retry_due"].includes(item.status);
        const [status, tone] = Object.hasOwn(statuses, item.status) ? statuses[item.status] : ["Chưa rõ", "muted"];
        const time = item.enabled && item.retry_at
            ? `<time datetime="${esc(item.retry_at)}">${esc(ui().stamp(item.retry_at))}</time>` : "—";
        return `<tr data-source="${id}">
            <th scope="row"><strong>${name}</strong><br><small>${id}</small></th>
            <td>${esc(item.priority)}</td>
            <td><span aria-label="API key được che">${esc(item.key_mask)}</span></td>
            <td>${ui().badge(status, tone)}</td>
            <td>${time}</td>
            <td>
                <button type="button" class="text-button" data-action="edit" aria-label="Sửa ${name}">Sửa</button>
                <button type="button" class="text-button" data-action="toggle" aria-label="${item.enabled ? "Tắt" : "Bật"} ${name}">${item.enabled ? "Tắt" : "Bật"}</button>
                ${canRestore ? `<button type="button" class="text-button" data-action="restore" aria-label="Cho phép ${name} thử lại">Cho phép thử lại</button>` : ""}
            </td></tr>`;
    }

    function render(root, data) {
        root.innerHTML = `<p>Nguồn có số ưu tiên nhỏ hơn được dùng trước. Nguồn hết hạn mức được kiểm tra lại ở lượt tạo giọng nói tiếp theo sau thời gian chờ.</p>
            <div class="cartesia-toolbar">
                <button type="button" class="primary-button compact" data-add>Thêm nguồn</button>
                <button type="button" class="text-button" data-refresh>Làm mới</button>
            </div>
            <p id="cartesia-status" class="cartesia-message" role="status" tabindex="-1"></p>
            <section class="admin-panel" id="cartesia-editor" aria-labelledby="cartesia-editor-title" hidden></section>
            <section class="admin-panel" aria-labelledby="cartesia-sources-title">
                <h2 id="cartesia-sources-title">Các nguồn</h2>
                ${data.keys.length ? `<div class="cartesia-table-scroll" tabindex="0" role="region" aria-label="Danh sách nguồn Cartesia">
                    <table class="cartesia-table"><thead><tr><th scope="col">Nguồn</th><th scope="col">Ưu tiên</th>
                    <th scope="col">API key</th><th scope="col">Trạng thái</th><th scope="col">Kiểm tra tiếp theo</th>
                    <th scope="col">Thao tác</th></tr></thead><tbody>${data.keys.map(row).join("")}</tbody></table></div>`
                    : '<p class="admin-empty">Chưa có nguồn Cartesia.</p>'}
            </section>`;
        root.querySelector("[data-add]").onclick = event => edit(root, data.revision, event.currentTarget);
        root.querySelector("[data-refresh]").onclick = async () => {
            if (!ui().canLeave()) return;
            await show();
            root.querySelector("[data-refresh]")?.focus();
        };
        const keys = new Map(data.keys.map(item => [item.id, item]));
        root.querySelectorAll("[data-action]").forEach(button => {
            button.onclick = () => {
                const item = keys.get(button.closest("[data-source]").dataset.source);
                if (button.dataset.action === "edit") return edit(root, data.revision, button, item);
                if (!ui().canLeave()) return;
                const path = "/" + encodeURIComponent(item.id);
                if (button.dataset.action === "restore") {
                    return write(root, path + "/restore", "POST", {revision: data.revision},
                        "Nguồn có thể thử lại ở lượt tạo giọng nói tiếp theo.");
                }
                return write(root, path, "PUT",
                    {revision: data.revision, name: item.name, priority: item.priority, enabled: !item.enabled},
                    item.enabled ? "Đã tắt nguồn." : "Đã bật nguồn.");
            };
        });
    }

    function edit(root, revision, trigger, item) {
        if (!ui().canLeave()) return;
        const editor = root.querySelector("#cartesia-editor");
        editor.innerHTML = `<h2 id="cartesia-editor-title">${item ? "Sửa nguồn" : "Thêm nguồn"}</h2>
            <form data-admin-dirty="cartesia-source" autocomplete="off">
                <div class="cartesia-form-grid">
                    <label>Mã nguồn<input name="id" required pattern="[a-zA-Z0-9_\\-]{1,64}" maxlength="64"
                        value="${esc(item?.id)}" ${item ? "readonly" : ""}></label>
                    <label>Tên hiển thị<input name="name" required maxlength="120" value="${esc(item?.name)}"></label>
                    <label>Ưu tiên<input name="priority" type="number" min="0" max="2147483647" step="1" required
                        value="${esc(item?.priority ?? 0)}"></label>
                    <label>API key${item ? " mới" : ""}<input name="apiKey" type="password" autocomplete="new-password"
                        maxlength="512" ${item ? 'aria-describedby="cartesia-key-help"' : "required"}>
                        ${item ? '<small id="cartesia-key-help">Để trống để giữ key hiện tại.</small>' : ""}</label>
                </div>
                <label class="cartesia-toggle"><input type="checkbox" name="enabled" ${item?.enabled ? "checked" : ""}> Bật nguồn</label>
                <div class="cartesia-toolbar">
                    <button type="submit" class="primary-button compact">Lưu nguồn</button>
                    <button type="button" class="text-button" data-cancel>Hủy</button>
                </div>
                <p data-error class="cartesia-message" role="alert" tabindex="-1"></p>
            </form>`;
        editor.hidden = false;
        ui().track(editor);
        const form = editor.querySelector("form");
        editor.querySelector("[data-cancel]").onclick = () => {
            if (!ui().canLeave()) return;
            editor.hidden = true;
            editor.replaceChildren();
            trigger.focus();
        };
        form.onsubmit = event => {
            event.preventDefault();
            const values = new FormData(form);
            const name = values.get("name").trim();
            const key = values.get("apiKey");
            if (!name) return fieldError(form, "name", "Nhập tên nguồn.");
            if (key && !/^[!-~]+$/.test(key)) return fieldError(form, "apiKey", "API key chỉ chứa ký tự ASCII và không có khoảng trắng.");
            const body = {revision, name, priority: Number(values.get("priority")), enabled: values.has("enabled")};
            if (key) body.apiKey = key;
            form.elements.apiKey.value = "";
            return write(root, "/" + encodeURIComponent(values.get("id")), item ? "PUT" : "POST",
                body, "Đã lưu nguồn.", form);
        };
        form.elements[item ? "name" : "id"].focus();
    }

    function fieldError(form, field, message) {
        try { ui().fieldError(form, field, message); } catch (_) {}
    }

    function write(root, path, method, body, message, form) {
        const request = generation;
        const errorNode = form?.querySelector("[data-error]");
        if (errorNode) errorNode.textContent = "";
        return ui().busy(root, async () => {
            try {
                await api(path, {method, body});
            } catch (error) {
                if (request !== generation) return;
                const hint = error.status === 409
                    ? "Danh sách đã thay đổi hoặc nguồn không còn ở trạng thái phù hợp. Làm mới danh sách trước khi thử lại."
                    : error.message;
                if (errorNode) {
                    errorNode.textContent = hint;
                    errorNode.focus();
                } else announce(root, hint);
                return;
            }
            if (request !== generation) return;
            ui().clean(form);
            await show(message);
        });
    }

    window.DictaLabCartesia = {show, leave};
})();
