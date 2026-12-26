var recommended = "",
  recommendedSources = [],
  recommendedEpg = "",
  epgUrls = [],
  playlistSources = [],
  playlistGroups = [],
  mergeBusy = false;

// Keep unsaved source edits when visiting the independent group-management page.
// Drafts are scoped to this browser tab/origin and never override changed TV configuration.
var channelPageRendered = false,
  channelBaseSources = "",
  channelBaseEpg = "[]";
function channelSourceSnapshot(sources) {
  return JSON.stringify(
    sources.map(function (source) {
      return {
        id: source.id,
        name: source.name,
        location: source.location,
        enabled: source.enabled !== false,
        type: source.type || "m3u",
        username: source.username || "",
        password: source.password || "",
        mac: source.mac || ""
      };
    })
  );
}
function saveChannelDraft() {
  if (!channelPageRendered) return;
  try {
    sessionStorage.setItem(
      "ntv.channelDraft",
      JSON.stringify({
        baseSources: channelBaseSources,
        sources: playlistSources.map(function (source) {
          var saved = {};
          for (var key in source) if (Object.prototype.hasOwnProperty.call(source, key)) saved[key] = source[key];
          if (saved._kind === "loading") { saved._kind = "bad"; saved._status = "上次操作未完成，请重试"; }
          return saved;
        }),
        baseEpg: channelBaseEpg,
        epgUrls: epgUrls
      })
    );
  } catch (error) {
    /* Storage can be unavailable in a restricted WebView. */
  }
}
function readChannelDraft() {
  try {
    return JSON.parse(sessionStorage.getItem("ntv.channelDraft") || "null");
  } catch (error) {
    return null;
  }
}
function saveEpgEnabled() {
  var input = document.getElementById("epgEnabled");
  api("/api/settings", {epgEnabled: input.checked}, function(error) {
    if(error){input.checked=!input.checked;toast(error.message,true);return;}
    toast(input.checked ? "已开启节目单" : "已关闭节目单");
  });
}
function saveAutoUpdateChannelList() {
  var input = document.getElementById("autoUpdateChannelList");
  api("/api/settings", { autoUpdateChannelList: input.checked }, function (error) {
    if (error) {
      input.checked = !input.checked;
      toast(error.message, true);
      return;
    }
    toast(input.checked ? "已开启冷启动自动更新" : "已关闭自动更新频道列表");
  });
}

function newPlaylistSource(name, location, type) {
  return {
    id: "source_" + Date.now() + "_" + Math.floor(Math.random() * 10000),
    name: name || "频道源 " + (playlistSources.length + 1),
    location: location || "",
    enabled: true,
    type: type || "m3u",
    username: "",
    password: "",
    mac: "",
    _editing: true
  };
}

function addPlaylistSource() {
  playlistSources.push(newPlaylistSource("", "", "m3u"));
  renderPlaylistSources();
  var items = document.getElementById("playlistSources").getElementsByClassName("source-location");
  if (items.length) items[items.length - 1].focus();
}

function addXcSource() {
  var source = newPlaylistSource("XC 面板源", "", "xc");
  playlistSources.push(source);
  renderPlaylistSources();
  var items = document.getElementById("playlistSources").getElementsByClassName("source-location");
  if (items.length) items[items.length - 1].focus();
}

function addSpSource() {
  var source = newPlaylistSource("SP 门户源", "", "sp");
  playlistSources.push(source);
  renderPlaylistSources();
  var items = document.getElementById("playlistSources").getElementsByClassName("source-location");
  if (items.length) items[items.length - 1].focus();
}

function addLocalPlaylistSource() {
    var source = newPlaylistSource("", "");
    playlistSources.push(source);
    renderPlaylistSources();
    choosePlaylistFile(source);
}

function openRecommendedSourcePicker() {
  var picker = document.getElementById("recommendedSourcePicker"),
    choices = document.getElementById("recommendedSourceChoices"),
    items = recommendedSources.length
      ? recommendedSources
      : [{ name: "网页电视台", url: recommended }];
  choices.innerHTML = "";
  for (var i = 0; i < items.length; i++) {
    var source = items[i],
      button = document.createElement("button"),
      name = document.createElement("b"),
      detail = document.createElement("span");
    button.className = "source-choice";
    button.type = "button";
    name.textContent = source.name || "推荐频道源";
    detail.textContent = source.url || "";
    button.appendChild(name);
    button.appendChild(detail);
    button._source = source;
    button.onclick = function () {
      addRecommendedSource(this._source);
    };
    choices.appendChild(button);
  }
  picker.className = "source-picker show";
}

function closeRecommendedSourcePicker(event) {
  var picker = document.getElementById("recommendedSourcePicker");
  if (event && event.target !== picker) return;
  picker.className = "source-picker";
}

function addRecommendedSource(source) {
  source = source || { name: "推荐频道源", url: recommended };
  if (!source.url) {
    toast("推荐源地址不可用", true);
    return;
  }
  for (var i = 0; i < playlistSources.length; i++) {
    if (playlistSources[i].location === source.url) {
      closeRecommendedSourcePicker();
      toast("“" + (source.name || "推荐源") + "”已经添加");
      return;
    }
  }
  playlistSources.push(newPlaylistSource(source.name || "推荐频道源", source.url));
  closeRecommendedSourcePicker();
  renderPlaylistSources();
  toast("已添加“" + (source.name || "推荐源") + "”");
}

function removePlaylistSource(index) {
  if (mergeBusy || playlistFileBusy) return;
  playlistSources.splice(index, 1);
  saveChannelDraft();
  renderPlaylistSources();
}

function setPlaylistSourceEditing(source, editing) {
  if (mergeBusy || !source) return;
  source._editing = editing === true;
  renderPlaylistSources();
  if (source._editing) {
    var inputs = document.getElementById("playlistSources").getElementsByClassName("source-location");
    for (var i = 0; i < inputs.length; i++)
      if (inputs[i]._source === source) {
        inputs[i].focus();
        break;
      }
  }
}

function collapsePlaylistSourceEditors() {
  for (var i = 0; i < playlistSources.length; i++) playlistSources[i]._editing = false;
}

function updateConfigStats(groupCount, channelCount) {
  var enabled = 0;
  for (var i = 0; i < playlistSources.length; i++)
    if (playlistSources[i].enabled !== false) enabled++;
  document.getElementById("configSourceStat").textContent = enabled + " 个来源";
  if (typeof groupCount === "number")
    document.getElementById("configGroupStat").textContent = groupCount + " 个分组";
  if (typeof channelCount === "number")
    document.getElementById("configChannelStat").textContent = channelCount + " 个频道";
}

function builtinOnlineHidden() {
  return !!(forumPerms && forumPerms.loggedIn && forumPerms.maxSources === 0);
}
function renderPlaylistSources() {
  var list = document.getElementById("playlistSources");
  list.innerHTML = "";
  var hiddenBuiltin = builtinOnlineHidden();
  if (!playlistSources.length || (hiddenBuiltin && playlistSources.length === 1
      && playlistSources[0].id === "default-online")) {
    var empty = document.createElement("p");
    empty.className = "hint";
    empty.textContent = hiddenBuiltin
      ? "当前用户组配额为 0，在线源（含内置）已全部停用。"
      : "还没有频道来源，可添加源地址或推荐源。";
    list.appendChild(empty);
    updateConfigStats();
    return;
  }
  for (var i = 0; i < playlistSources.length; i++) {
    var source = playlistSources[i];
    if (hiddenBuiltin && source.id === "default-online") continue;
    var item = document.createElement("div");
    item.className = "source-item" + (source._kind ? " " + source._kind : "");
    var head = document.createElement("div");
    head.className = "source-head";
    var enabled = document.createElement("input");
    enabled.type = "checkbox";
    enabled.className = "source-toggle";
    enabled.checked = source.enabled !== false;
    enabled.disabled = mergeBusy;
    enabled.setAttribute("aria-label", "启用频道源");
    enabled._source = source;
    enabled.onchange = function () {
      this._source.enabled = this.checked;
      this._source._status = "";
      this._source._kind = "";
      updateConfigStats();
    };
    var name = document.createElement("input");
    name.className = "source-name";
    name.placeholder = "来源名称";
    name.value = source.name || "";
    name.disabled = mergeBusy;
    name._source = source;
    name.oninput = function () {
      this._source.name = this.value;
    };
    var edit = document.createElement("button");
    edit.type = "button";
    edit.className = "source-edit";
    edit.textContent = source._editing ? "完成" : "编辑";
    edit.disabled = mergeBusy;
    edit.setAttribute("aria-expanded", source._editing ? "true" : "false");
    edit._source = source;
    edit.onclick = function () {
      setPlaylistSourceEditing(this._source, !this._source._editing);
    };
    var remove = document.createElement("button");
    remove.className = "source-delete";
    remove.textContent = "删除";
    remove.disabled = mergeBusy;
    remove._index = i;
    remove.onclick = function () {
      removePlaylistSource(this._index);
    };
    head.appendChild(enabled);
    head.appendChild(name);
    var srcTagType = source.type || "m3u";
    if (srcTagType === "xc" || srcTagType === "sp") {
      var tag = document.createElement("span");
      tag.className = "source-type-tag";
      tag.textContent = srcTagType === "xc" ? "XC" : "SP";
      head.appendChild(tag);
    }
    head.appendChild(edit);
    head.appendChild(remove);
    var srcType = source.type || "m3u";
    var isResolver = srcType === "xc" || srcType === "sp";
    var row = document.createElement("div");
    // XC/SP 源用纵向布局：地址框独占一行，凭据单独一行，避免地址框被挤到看不见
    row.className = isResolver ? "source-location-row source-resolver-row" : "source-location-row";
    var location = document.createElement("input");
    location.className = "source-location";
    location.type = "text";
    location.inputMode = "url";
    location.placeholder = srcType === "xc"
      ? "XC 面板地址，例如 http://host:port"
      : srcType === "sp"
        ? "SP 门户地址，例如 http://host:port"
        : "粘贴 M3U / M3U8 / TXT 地址";
    location.value = source.location || "";
    location.disabled = mergeBusy;
    location._source = source;
    location.oninput = function () {
      this._source.location = this.value;
      this._source._status = "";
      this._source._kind = "";
    };
    location.onchange = function () {
      var problem = isResolver
        ? playlistResolverProblem(this.value, srcType, this._source.username, this._source.password, this._source.mac)
        : playlistAddressProblem(this.value, true);
      this._source._status = problem ? playlistFormatError(this._source, 0, this.value, problem).message : "等待刷新";
      this._source._kind = problem ? "bad" : "";
      renderPlaylistSources();
    };
    row.appendChild(location);
    if (isResolver) {
      var cred = document.createElement("div");
      cred.className = "source-xc-cred";
      if (srcType === "xc") {
        var user = document.createElement("input");
        user.type = "text";
        user.placeholder = "账号";
        user.value = source.username || "";
        user.disabled = mergeBusy;
        user._source = source;
        user.oninput = function () { this._source.username = this.value; };
        var pass = document.createElement("input");
        pass.type = "password";
        pass.placeholder = "密码";
        pass.value = source.password || "";
        pass.disabled = mergeBusy;
        pass._source = source;
        pass.oninput = function () { this._source.password = this.value; };
        cred.appendChild(user);
        cred.appendChild(pass);
      } else {
        var mac = document.createElement("input");
        mac.type = "text";
        mac.placeholder = "MAC 地址，例如 00:11:22:33:44:55";
        mac.value = source.mac || "";
        mac.disabled = mergeBusy;
        mac._source = source;
        mac.oninput = function () { this._source.mac = this.value; };
        cred.appendChild(mac);
      }
      row.appendChild(cred);
    } else {
      var file = document.createElement("button");
      file.type = "button";
      file.className = "source-file";
      file.disabled = mergeBusy;
      file.title = "选择本地频道源文件";
      file.setAttribute("aria-label", "选择本地频道源文件");
      file.innerHTML =
        '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6.5 3.5h7l4 4v13h-11z"/><path d="M13.5 3.5v4h4M9 12h6M9 16h6"/></svg><span>本地</span>';
      file._source = source;
      file.onclick = function () {
        choosePlaylistFile(this._source);
      };
      row.appendChild(file);
    }
    var status = document.createElement("div");
    status.className = "source-state";
    status.textContent =
      source.enabled === false ? "已关闭，不参与刷新" : source._status || "等待刷新";
    item.appendChild(head);
    if (source._editing) {
      item.appendChild(row);
    }
    item.appendChild(status);
    list.appendChild(item);
  }
  updateConfigStats();
}
function updateMergedConfigStatsFromGroups() {
  if (state && state.settings.playlistGroupStats) {
    var stats = state.settings.playlistGroupStats;
    updateConfigStats(stats.groupCount, stats.channelCount);
    return;
  }
  if (!state || !state.settings.mobileMergedPlaylist) return;
  var total = 0;
  for (var i = 0; i < playlistGroups.length; i++)
    total += Number(playlistGroups[i].channelCount) || 0;
  updateConfigStats(playlistGroups.length, total);
}
var playlistFileTarget = null, playlistFileBusy = false;

function choosePlaylistFile(source) {
  if (playlistFileBusy || mergeBusy) { toast("请等待当前操作完成", true); return; }
  playlistFileTarget = source.id;
  var picker = document.getElementById("playlistFilePicker");
  picker.value = "";
  picker.click();
}

function playlistFileSelected(picker) {
  var file = picker.files && picker.files[0], source = null, id = playlistFileTarget;
  playlistFileTarget = null;
  if (!file || playlistFileBusy) return;
  // Polling may have replaced source objects while the system picker was open.
  for (var i = 0; i < playlistSources.length; i++)
    if (playlistSources[i].id === id) { source = playlistSources[i]; break; }
  if (!source) { toast("该频道源已移除，请重新选择", true); return; }
  if (!file.size) { toast("所选文件为空，请重新选择", true); return; }
  if (file.size > 64 * 1024 * 1024) { toast("频道文件不能超过 64 MB", true); return; }
  playlistFileBusy = true;
  var request = null, reader = null, finished = false, timer;
  function status(text) {
    source._status = text; source._kind = "loading"; renderPlaylistSources();
  }
  function complete(error, data) {
    if (finished) return;
    finished = true;
    clearTimeout(timer);
    playlistFileBusy = false;
    if (error) {
      source._status = error; source._kind = "bad";
    } else {
      source.location = data.location;
      if (Number(data.bookmarkCount) > 0) source.name = "Chrome 书签";
      else if (!source.name || /^频道源\s+\d+$/.test(source.name))
        source.name = String(data.name || file.name).replace(/\.(m3u8?|txt|html?)$/i, "");
      source._status = Number(data.bookmarkCount) > 0
        ? "已缓存 " + data.bookmarkCount + " 个书签，等待刷新"
        : "文件已就绪，等待手机合并";
      source._kind = "good";
    }
    renderPlaylistSources();
    saveChannelDraft();
    toast(error || (Number(data && data.bookmarkCount) > 0
      ? "已导入 " + data.bookmarkCount + " 个浏览器书签"
      : "本地文件已添加"), !!error);
  }
  function deadline(ms, message) {
    clearTimeout(timer);
    timer = setTimeout(function () {
      complete(message);
      if (request) request.abort();
      if (reader && reader.readyState === 1) reader.abort();
    }, ms);
  }
  function upload(body) {
    if (finished) return;
    status("正在保存 " + file.name);
    deadline(60000, "保存超时，请检查手机与电视的连接后重新选择文件");
    try {
      request = new XMLHttpRequest();
      request.open("POST", "/api/playlist/upload?id=" + encodeURIComponent(source.id || "")
        + "&name=" + encodeURIComponent(file.name || "本地频道源"), true);
      request.timeout = 60000;
      request.setRequestHeader("Content-Type", "application/octet-stream");
      request.onreadystatechange = function () {
        if (request.readyState !== 4 || request.status === 0 || finished) return;
        var data;
        try { data = JSON.parse(request.responseText); }
        catch (error) { complete("电视返回了无效数据，请重试"); return; }
        if (!data || request.status < 200 || request.status >= 300 || data.ok === false) {
          complete(data && data.message || "本地文件保存失败：HTTP " + request.status); return;
        }
        if (!data.location) { complete("电视未返回文件保存位置，请重试"); return; }
        complete(null, data);
      };
      request.onerror = function () { complete("无法把文件发送到电视，请检查局域网连接"); };
      request.ontimeout = function () { complete("保存超时，请检查局域网连接后重试"); };
      request.onabort = function () { complete("文件保存已取消，请重新选择"); };
      request.send(body);
    } catch (error) { complete("无法发送所选文件：" + error.message); }
  }
  status("正在读取 " + file.name);
  deadline(30000, "读取文件超时，请将文件下载到手机后重新选择");
  if (typeof FileReader === "undefined") { upload(file); return; }
  try {
    reader = new FileReader();
    reader.onload = function () { upload(reader.result); };
    reader.onerror = function () { complete("无法读取所选文件，请检查文件访问权限后重新选择"); };
    reader.onabort = function () { complete("文件读取已取消，请重新选择"); };
    reader.readAsArrayBuffer(file);
  } catch (error) { complete("无法读取所选文件：" + error.message); }
}

function chooseKu9JsFile() {
  var picker = document.getElementById("ku9JsFilePicker");
  picker.value = "";
  picker.click();
}

function ku9JsFileSelected(picker) {
  var file = picker.files && picker.files[0];
  if (!file) return;
  if (!/^[A-Za-z0-9_.-]+\.js$/i.test(file.name || "")) {
    toast("请选择名称只含字母、数字、点、横线或下划线的 .js 文件", true);
    return;
  }
  if (!file.size) {
    toast("JS 文件内容为空", true);
    return;
  }
  if (file.size > 2 * 1024 * 1024) {
    toast("JS 文件不能超过 2 MB", true);
    return;
  }
  if (!window.confirm("上传 " + file.name + "？如果电视中已有同名文件将被覆盖。")) return;
  var button = document.getElementById("ku9JsUploadButton"),
    status = document.getElementById("ku9JsUploadStatus");
  button.disabled = true;
  button.textContent = "上传中…";
  status.textContent = "正在读取 " + file.name;
  function complete(message, bad) {
    button.disabled = false;
    button.textContent = "选择文件";
    status.textContent = message;
    toast(message, bad);
  }
  function upload(body) {
    var request = new XMLHttpRequest();
    status.textContent = "正在发送 " + file.name;
    request.open("POST", "/api/ku9/script/upload?name=" + encodeURIComponent(file.name), true);
    request.timeout = 60000;
    request.setRequestHeader("Content-Type", "application/octet-stream");
    request.onreadystatechange = function () {
      if (request.readyState !== 4 || request.status === 0) return;
      var data;
      try {
        data = JSON.parse(request.responseText);
      } catch (error) {
        complete("电视返回了无效数据", true);
        return;
      }
      if (request.status < 200 || request.status >= 300 || data.ok === false) {
        complete(data.message || "JS 文件上传失败", true);
        return;
      }
      complete(
        (data.replaced ? "已覆盖 " : "已上传 ") + (data.name || file.name) + "，电视已校验可读取",
        false
      );
    };
    request.onerror = function () {
      complete("无法把 JS 文件发送到电视，请确认手机与电视处于同一局域网", true);
    };
    request.ontimeout = function () {
      complete("上传超时，请检查局域网连接后重试", true);
    };
    request.send(body);
  }
  if (typeof FileReader === "undefined") {
    upload(file);
    return;
  }
  var reader = new FileReader();
  reader.onload = function () {
    upload(reader.result);
  };
  reader.onerror = function () {
    complete("无法读取所选 JS 文件", true);
  };
  reader.readAsArrayBuffer(file);
}

function cleanPlaylistSources() {
  var cleaned = [];
  for (var i = 0; i < playlistSources.length; i++) {
    var source = playlistSources[i],
      name = String(source.name || "").replace(/^\s+|\s+$/g, ""),
      location = String(source.location || "").replace(/^\s+|\s+$/g, "");
    if (!name && !location) continue;
    var problem = playlistAddressProblem(location, true);
    if (problem && source.enabled !== false) {
      var error = playlistFormatError(source, 0, source.location, problem);
      source._status = error.message;
      source._kind = "bad";
      renderPlaylistSources();
      throw error;
    }
    var type = source.type || "m3u";
    if (type === "xc" || type === "sp") {
      var username = String(source.username || "").replace(/^\s+|\s+$/g, "");
      var password = String(source.password || "").replace(/^\s+|\s+$/g, "");
      var credentialsProblem = playlistResolverProblem(
        location, type, username, password, String(source.mac || "").trim());
      if (credentialsProblem && source.enabled !== false) {
        var xcError = playlistFormatError(source, 0, location, credentialsProblem);
        source._status = xcError.message;
        source._kind = "bad";
        renderPlaylistSources();
        throw xcError;
      }
      cleaned.push({
        id: source.id || "",
        name: name || (type === "xc" ? "XC 面板源" : "SP 门户源") + " " + (cleaned.length + 1),
        location: location,
        enabled: source.enabled !== false,
        type: type,
        username: username,
        password: password,
        mac: String(source.mac || "").trim()
      });
      continue;
    }
    cleaned.push({
      id: source.id || "",
      name: name || "频道源 " + (cleaned.length + 1),
      location: location,
      enabled: source.enabled !== false
    });
  }
  return cleaned;
}

function playlistResolverProblem(location, type, username, password, mac) {
  if (!/^https?:\/\//i.test(location)) {
    return (type === "sp" ? "门户地址" : "面板地址") + "需要以 http:// 或 https:// 开头";
  }
  if (type === "sp") {
    if (!mac) return "请填写 SP 门户 MAC 地址";
    return "";
  }
  // XC 订阅直链（get.php?... 或带 type=m3u 参数）：账号密码已含在链接里，可留空
  var lower = location.toLowerCase();
  var isSubscribe = lower.indexOf("get.php") >= 0 || lower.indexOf("type=m3u") >= 0
    || lower.indexOf("m3u_plus") >= 0 || lower.indexOf("output=") >= 0;
  if (isSubscribe) return "";
  if (!username) return "请填写 XC 面板账号";
  if (!password) return "请填写 XC 面板密码";
  return "";
}

function setMergeUi(title, detail, stateName) {
  var panel = document.getElementById("mergePanel");
  panel.className = "merge-panel" + (stateName ? " " + stateName : "");
  document.getElementById("mergeTitle").textContent = title;
  document.getElementById("mergeDetail").textContent = detail || "";
}

function setSourceState(source, text, kind) {
  source._status = text;
  source._kind = kind || "";
  renderPlaylistSources();
}

function isLocalPlaylistLocation(location) {
  return /^(file|content):\/\//i.test(location) || location.charAt(0) === "/";
}

function playlistFormatError(source, line, value, reason) {
  var error = new Error("来源：" + (source.name || "频道来源") + (line ? " · 第 " + line + " 行" : "")
    + "\n错误内容：" + (value == null || value === "" ? "（空）" : value)
    + "\n格式问题：" + reason);
  error.playlistFormat = true;
  return error;
}

function playlistAddressProblem(value, sourceLocation) {
  var text = String(value || "").replace(/^\s+|\s+$/g, "");
  if (!text) return "请填写地址，或通过“本地”按钮选择频道文件";
  if (/#genre#/i.test(text)) return "#genre# 是分组标记，应单独写成“分组名称,#genre#”，不能拼在地址后面";
  if (/^\[.*\]\(/.test(text)) return "请填写纯网址，不要粘贴 Markdown 的 [文字](网址) 格式";
  if (sourceLocation && isLocalPlaylistLocation(text)) return "";
  // 一行多线路（url1#url2#url3）：逐段校验，只要每段都是完整地址就放行。
  var segments = splitPlaylistAddresses(text);
  if (segments.length > 1) {
    for (var i = 0; i < segments.length; i++) {
      var segmentProblem = playlistAddressProblem(segments[i], sourceLocation);
      if (segmentProblem) return "第 " + (i + 1) + " 条线路：" + segmentProblem;
    }
    return "";
  }
  // sp:// 占位地址历史上用 "|" 分隔 base/mac/cmd；vc362 起改成 "."，两种都要放行，
  // 否则旧缓存里的 SP 频道会被整批判成"格式错误"（表现为解析 0 个频道）。
  var spPlaceholder = /^sp:\/\//i.test(text);
  if (/[\s<>"\\^`{}]/.test(text) || (!spPlaceholder && /\|/.test(text)))
    return "网址包含空格或非法字符，请使用编码后的完整网址";
  if (/%(?![0-9a-f]{2})/i.test(text)) return "百分号后需要两位十六进制编码，例如空格应写为 %20";
  if (/^webview:\/\//i.test(text) && !sourceLocation) text = text.replace(/^webview:\/\//i, "");
  if (!sourceLocation && /^(p[2-8]p|tvbus[0-9]*|sop|mitv|mk|sp|c38):\/\//i.test(text)) return "";
  var absolute = /^(https?|rtmps?|rtmpt|rtsp|rtp|udp):\/\/([^/?#]+)/i.exec(text);
  if (absolute) {
    if (sourceLocation && !/^https?:/i.test(text)) return "频道列表来源需要 HTTP/HTTPS 地址，或选择本地文件";
    // 浏览器 URL API 对 rtmp/rtsp/rtp/udp 等非标准协议不解析 hostname（恒为空），
    // 域名校验只能用于 http/https，否则 rtmp 频道会被误判"缺少域名"而排除
    if (/^https?:/i.test(text) && typeof URL === "function") {
      try { if (!new URL(text).hostname) return "网址缺少服务器域名或 IP"; }
      catch (error) { return "网址的服务器、端口或字符格式不正确"; }
    }
    return "";
  }
  if (sourceLocation) return "请填写以 http:// 或 https:// 开头的完整频道列表地址，或选择本地文件";
  if (/^[a-z][a-z0-9+.-]*:/i.test(text)) return "协议或服务器地址不正确";
  return ""; // M3U files may use paths relative to the playlist URL.
}

/**
 * 把一行里的多条线路拆开：IPTV 源常用 "url1#url2#url3" 表示同一频道多条备用线路，
 * 中间还可能夹线路名（url1#线路2#url2）。只保留像地址的段；
 * 只有一段像地址时（例如 "xxx.m3u8#t=10" 这种 fragment）整串原样保留。
 */
function splitPlaylistAddresses(value) {
  var text = String(value || "").replace(/^\s+|\s+$/g, "").replace(/\uFF03/g, "#");
  if (!text) return [];
  if (text.indexOf("#") < 0) return [text];
  var scheme = /^(https?|rtmps?|rtmpt|rtsp|rtp|udp|webview|wkl|p[2-8]p|tvbus[0-9]*|sop|mitv|mk|sp|c38):\/\//i;
  var parts = text.split("#"), urls = [];
  for (var i = 0; i < parts.length; i++) {
    var candidate = parts[i].replace(/^\s+|\s+$/g, "");
    if (!candidate || !scheme.test(candidate)) continue;
    if (urls.indexOf(candidate) < 0) urls.push(candidate);
  }
  if (!urls.length) return [text];
  if (urls.length === 1) return scheme.test(text) ? [text] : [urls[0]];
  return urls;
}

var githubWorkingPrefix = "", githubWorkingUntil = 0, githubFailedUntil = {}, githubRouteSetting = "";
function githubSourceRoutes(value) {
  var url = String(value || "").replace(/^\s+|\s+$/g, ""),
    settings = state && state.settings || {},
    prefix = settings.githubProxyBaseUrl || "https://gh-proxy.org/",
    known = [prefix, "https://gh-proxy.org/", "https://gh-proxy.com/",
      "https://ghfile.geekertao.top/", "https://github-proxy.memory-echoes.cn/", "https://github.tbap.top/"],
    setting = prefix + ":" + (settings.githubProxyEnabled !== false), now = Date.now();
  if (setting !== githubRouteSetting) {
    githubRouteSetting = setting; githubWorkingPrefix = ""; githubFailedUntil = {};
  }
  for (var i = 0; i < known.length; i++)
    if (url.indexOf(known[i]) === 0) { url = url.substring(known[i].length); break; }
  var anchor = document.createElement("a"); anchor.href = url;
  var host = String(anchor.hostname || "").toLowerCase();
  var github = /^https?:\/\//i.test(url) && (host === "github.com" || host === "raw.githubusercontent.com" ||
    host === "objects.githubusercontent.com" || host === "release-assets.githubusercontent.com");
  if (!github) return [{url:value, prefix:""}];
  if (settings.githubProxyEnabled === false) return [{url:url, prefix:""}];
  if (githubWorkingPrefix && githubWorkingUntil > now) known.unshift(githubWorkingPrefix);
  var routes = [], seen = {};
  for (var j = 0; j < known.length; j++) {
    var route = known[j];
    if (seen[route]) continue;
    seen[route] = true;
    if (githubFailedUntil[route] > now) continue;
    routes.push({url:route + url, prefix:route});
  }
  return routes;
}
function githubProxySourceUrl(value) {
  var routes = githubSourceRoutes(value);
  return routes.length ? routes[0].url : value;
}

function isResolverPlaylistSource(source) {
  if (!source) return false;
  if (source.type === "xc" || source.type === "sp") return true;
  for (var i = 0; i < (playlistSources || []).length; i++) {
    var s = playlistSources[i];
    if (s.location === source.location && (s.type === "xc" || s.type === "sp")) return true;
  }
  return false;
}
// XC 面板源在加载时展开成完整 get.php 订阅地址，当作普通 M3U 源加载。
// 拼出来的链接本身就是普通源，直接走普通源链路即可，不需要电视端 XcResolver。
function xcResolvedLocation(source) {
  if (!source || source.type !== "xc") return source ? String(source.location || "") : "";
  var loc = String(source.location || "").trim(), lower = loc.toLowerCase();
  // 已经是订阅直链：规范化参数（旧 mhop=k8m 等一律换成 type=m3u）。
  if (lower.indexOf("get.php") >= 0) {
    try {
      var u = new URL(loc), user = u.searchParams.get("username") || "",
        pass = u.searchParams.get("password") || "";
      if (user && pass)
        return u.protocol + "//" + u.host + u.pathname
          + "?username=" + encodeURIComponent(user)
          + "&password=" + encodeURIComponent(pass) + "&type=m3u";
    } catch (ignore) {}
    return loc;
  }
  var base = loc.replace(/\/+$/, "");
  return base + "/get.php?username=" + encodeURIComponent(String(source.username || "").trim())
    + "&password=" + encodeURIComponent(String(source.password || "").trim()) + "&type=m3u";
}

function requestPlaylistText(source, done) {
  var resolvedLocation = xcResolvedLocation(source),
    routes = githubSourceRoutes(resolvedLocation),
    githubSource = routes.length > 1 || routes.length && (routes[0].prefix ||
      /^https?:\/\/(github\.com|raw\.githubusercontent\.com|objects\.githubusercontent\.com|release-assets\.githubusercontent\.com)\//i.test(routes[0].url)),
    // XC/SP 动态源数据量很大、下载慢（SP 实测下载1.45MB需154秒+1203次create_link），
    // 放宽到 10 分钟（比电视端 600 秒略宽）；普通 M3U 源仍保持 25 秒。
    isResolver = isResolverPlaylistSource(source),
    readBudgetMs = isResolver ? 600000 : 25000,
    readBudgetLabel = isResolver ? "10分钟" : "25秒",
    index = 0, settled = false, nativeError = null, deadline = Date.now() + readBudgetMs,
    activeRequest = null,
    deadlineTimer = setTimeout(function () {
      finish(new Error("频道源读取超过" + readBudgetLabel + "，已放弃此来源，请稍后重试"));
    }, readBudgetMs);
  function finish(error, text) {
    if (settled) return;
    settled = true;
    clearTimeout(deadlineTimer);
    if (activeRequest && activeRequest.readyState !== 4) activeRequest.abort();
    done(error, text || "");
  }
  function nextRemote(lastError) {
    if (Date.now() >= deadline) {
      finish(new Error("频道源读取超过" + readBudgetLabel + "，已放弃此来源，请稍后重试"));
      return;
    }
    while (index < routes.length) {
      var route = routes[index++];
      if (!isLocalPlaylistLocation(route.url) && /^https?:\/\//i.test(route.url)) {
        loadRemote(route);
        return;
      }
    }
    finish(lastError || new Error("无法读取频道源"));
  }
  function loadRemote(route) {
    var request = new XMLHttpRequest(), completed = false;
    function complete(error) {
      if (completed || settled) return;
      completed = true;
      if (!error) {
        if (route.prefix) {
          githubWorkingPrefix = route.prefix;
          githubWorkingUntil = Date.now() + 300000;
          delete githubFailedUntil[route.prefix];
        }
        finish(null, request.responseText || "");
        return;
      }
      var status = request.status || 0;
      if (route.prefix && (!status || status === 403 || status === 408
          || status === 429 || status >= 500)) {
        githubFailedUntil[route.prefix] = Date.now() + 60000;
      } else index = routes.length;
      nextRemote(error);
    }
    try {
      activeRequest = request;
      request.open("GET", route.url, true);
      request.timeout = Math.max(1, Math.min(githubSource ? 8000 : readBudgetMs, deadline - Date.now()));
      request.onreadystatechange = function () {
        if (request.readyState !== 4 || request.status === 0) return;
        complete(request.status >= 200 && request.status < 300
          ? null : new Error("读取失败：HTTP " + request.status));
      };
      request.onerror = function () { complete(new Error((nativeError ? "电视读取失败：" + nativeError.message + "；" : "")
        + "手机直连失败，可能受到跨域限制或网络连接异常，请稍后重试")); };
      request.ontimeout = function () { complete(new Error("读取频道源超时，请检查连接")); };
      request.onabort = function () { complete(new Error("频道源读取已取消")); };
      request.send();
    } catch (error) { complete(error); }
  }
  var cached = new XMLHttpRequest(), cachedCompleted = false;
  function cachedFailed(error) {
    if (cachedCompleted || settled) return;
    cachedCompleted = true;
    nativeError = error;
    nextRemote(error);
  }
  cached.open("GET", "/api/playlist/source?location="
    + encodeURIComponent(resolvedLocation), true);
  // All routes share one deadline, including phone fallback.
  cached.timeout = githubSource ? 8000 : readBudgetMs;
  cached.onreadystatechange = function () {
    if (cached.readyState !== 4 || cached.status === 0) return;
    if (cached.status >= 200 && cached.status < 300) {
      cachedCompleted = true;
      finish(null, cached.responseText || "");
    } else {
      var message = "读取失败：HTTP " + cached.status;
      try { message = JSON.parse(cached.responseText).message || message; } catch (ignored) {}
      cachedFailed(new Error(message));
    }
  };
  cached.onerror = function () { cachedFailed(new Error("无法读取频道源")); };
  cached.ontimeout = function () { cachedFailed(new Error("读取频道源超时，请检查连接")); };
  cached.onabort = function () { cachedFailed(new Error("频道源读取已取消")); };
  activeRequest = cached;
  try { cached.send(); } catch (error) { cachedFailed(error); }
}

function playlistAttribute(line, name) {
  var match = new RegExp("(?:^|\\s)" + name + '="([^"]*)"', "i").exec(line);
  return match ? match[1] : "";
}

function playlistStreamUrl(value, base) {
  var text = String(value || "").replace(/^\s+|\s+$/g, "");
  if (/^(https?|rtmps?|rtmpt|rtsp|rtp|udp|webview|p[2-8]p|tvbus[0-9]*|sop|mitv|mk|sp|c38):\/\//i.test(text)) return text;
  if (!/^https?:\/\//i.test(base)) return "";
  try {
    return new URL(text, base).href;
  } catch (error) {
    return "";
  }
}

function playlistCatchupAttributes(line, defaults, base) {
  var result={}, keys=["catchup","catchup-source","catchup-days","catchup-correction","timeshift"];
  for(var i=0;i<keys.length;i++) {
    var key=keys[i],value=playlistAttribute(line,key);
    if(!value&&defaults)value=defaults[key]||"";
    if(value)result[key]=value;
  }
  var template=result["catchup-source"];
  if(template&&result.catchup!=="append"&&!/^[?&]/.test(template)&&!/^https?:\/\//i.test(template)) {
    try{result["catchup-source"]=new URL(template,base).href.replace(/%7B/gi,"{").replace(/%7D/gi,"}");}catch(ignore){}
  }
  return result;
}
function playlistCatchupText(attributes) {
  var text="";
  for(var key in attributes)if(Object.prototype.hasOwnProperty.call(attributes,key))
    text+=' '+key+'="'+escapePlaylistAttribute(attributes[key])+'"';
  return text;
}

function parsePlaylistOnPhone(text, source) {
  var lines = String(text || "")
      .replace(/^\uFEFF/, "")
      .replace(/\r/g, "")
      .split("\n"),
    group = "在线频道",
    pending = null,
    entries = [],
    epg = "",
    pendingLine = 0,
    warningCount = 0,
    firstWarning = "";
  function invalid(lineNumber, raw, reason) {
    warningCount++;
    if (!firstWarning) firstWarning = playlistFormatError(source, lineNumber, raw, reason).message;
  }
  function stream(value, lineNumber, raw) {
    var problem = playlistAddressProblem(value, false);
    if (problem) { invalid(lineNumber, raw, problem); return []; }
    // 一行多线路：拆成多条地址，全部挂到同一个频道上，播放时按顺序回退。
    var segments = splitPlaylistAddresses(value), urls = [];
    for (var s = 0; s < segments.length; s++) {
      var result = playlistStreamUrl(segments[s], source.location);
      if (!result) continue;
      if (urls.indexOf(result) < 0) urls.push(result);
    }
    if (!urls.length) invalid(lineNumber, raw, "无法解析频道地址；本地列表中的频道请使用完整网址");
    return urls;
  }
  function subtitle(value, lineNumber) {
    value = String(value || "").replace(/^\s+|\s+$/g, "").replace(/^(["'])(.*)\1$/, "$2");
    if (!value) return;
    var url = playlistStreamUrl(value, source.location);
    if (!/^https?:\/\//i.test(url)) { invalid(lineNumber, value, "字幕需要 HTTP/HTTPS 地址，本地列表请填写完整网址"); return; }
    if (pending.subtitleUrls.indexOf(url) < 0 && pending.subtitleUrls.length < 16) pending.subtitleUrls.push(url);
  }
  if (lines.length && /^#EXTM3U/i.test(lines[0]))
    epg = playlistAttribute(lines[0], "x-tvg-url") || playlistAttribute(lines[0], "url-tvg");
  for (var i = 0; i < lines.length; i++) {
    var line = lines[i].replace(/^\s+|\s+$/g, "");
    if (!line) continue;
    if (/^#EXTINF:/i.test(line)) {
      if (pending) invalid(pendingLine, lines[pendingLine - 1], "#EXTINF 后缺少频道播放地址");
      pendingLine = i + 1;
      var comma = line.lastIndexOf(",");
      pending = {
        name:
          comma >= 0
            ? line.substring(comma + 1).replace(/^\s+|\s+$/g, "")
            : playlistAttribute(line, "tvg-name"),
        group: playlistAttribute(line, "group-title") || group,
        epgId: playlistAttribute(line, "tvg-id"),
        logoUrl: playlistAttribute(line, "tvg-logo"),
        catchup: playlistCatchupAttributes(line, playlistCatchupAttributes(lines[0],null,source.location), source.location),
        subtitleUrls: [],
        radio: /^(true|1)$/i.test(playlistAttribute(line, "radio"))
      };
      subtitle(playlistAttribute(line, "subtitles") || playlistAttribute(line, "subtitle"), i + 1);
      continue;
    }
    if (pending && /^#EXTVLCOPT:sub-file=/i.test(line)) subtitle(line.substring(20), i + 1);
    if (line.charAt(0) === "#") {
      // 「#http://…」是防止播放器把裸地址当注释跳过的备用线路写法，不是注释。
      if (line.length > 1) {
        var backupTarget = pending || (entries.length ? entries[entries.length - 1] : null);
        if (backupTarget) {
          var backupUrls = stream(line.substring(1), i + 1, lines[i]);
          for (var b = 0; b < backupUrls.length; b++) entries.push({
            name: backupTarget.name || "未命名频道",
            group: backupTarget.group || group,
            epgId: backupTarget.epgId || "",
            logoUrl: backupTarget.logoUrl || "",
            radio: backupTarget.radio,
            catchup: backupTarget.catchup,
            subtitleUrls: backupTarget.subtitleUrls,
            url: backupUrls[b]
          });
        }
      }
      continue;
    }
    var url;
    if (pending) {
      var pendingUrls = stream(line, i + 1, lines[i]);
      for (var p = 0; p < pendingUrls.length; p++) entries.push({
        name: pending.name || "未命名频道",
        group: pending.group || group,
        epgId: pending.epgId || "",
        logoUrl: pending.logoUrl || "",
        radio: pending.radio,
        catchup: pending.catchup,
        subtitleUrls: pending.subtitleUrls,
        url: pendingUrls[p]
      });
      pending = null;
      continue;
    }
    var split = line.indexOf(",");
    if (split <= 0) {
      // 同一频道后面又跟了裸地址行（一行一个线路）：并入上一个频道。
      var previous = entries.length ? entries[entries.length - 1] : null;
      var extraUrls = previous ? stream(line, i + 1, lines[i]) : [];
      if (extraUrls.length) {
        for (var e = 0; e < extraUrls.length; e++) entries.push({
          name: previous.name,
          group: previous.group,
          epgId: previous.epgId || "",
          logoUrl: previous.logoUrl || "",
          radio: previous.radio,
          catchup: previous.catchup || {},
          subtitleUrls: previous.subtitleUrls || [],
          url: extraUrls[e]
        });
      } else {
        invalid(i + 1, lines[i], "需要“频道名称,播放地址”，或 M3U 的 #EXTINF 与地址两行格式");
      }
      continue;
    }
    var name = line.substring(0, split).replace(/^\s+|\s+$/g, ""),
      value = line.substring(split + 1).replace(/^\s+|\s+$/g, "");
    // Some TXT generators leave empty CSV columns after group markers.
    if (/^#genre#(?:\s*,\s*)*$/i.test(value)) {
      group = name || "在线频道";
      continue;
    }
    // Ignore empty columns before an explicit URL, never commas inside its query.
    value = value.replace(/^(?:,\s*)+(?=(?:https?|rtmps?|rtmpt|rtsp|rtp|udp|webview|p[2-8]p|tvbus[0-9]*|sop|mitv|mk|sp|c38):\/\/)/i, "");
    var csvUrls = stream(value, i + 1, lines[i]);
    for (var c = 0; c < csvUrls.length; c++)
      entries.push({
        name: name || "未命名频道",
        group: group,
        epgId: "",
        url: csvUrls[c]
      });
  }
  if (pending) invalid(pendingLine, lines[pendingLine - 1], "#EXTINF 后缺少频道播放地址");
  if (!entries.length && !warningCount) invalid(0, source.location, "没有找到可播放频道，请检查文件内容是否为 TXT 或 M3U 频道列表");
  return { entries: entries, epg: epg, warningCount: warningCount, firstWarning: firstWarning };
}

function canonicalPlaylistText(value) {
  return String(value || "")
    .toLowerCase()
    .replace(/[^a-z0-9+\u4e00-\u9fff]/g, "");
}

function canonicalPlaylistUrl(value) {
  var text = String(value || "")
    .replace(/^webview:\/\//i, "")
    .replace(/#.*$/, "")
    .replace(/\/$/, "")
    .toLowerCase();
  return text;
}

function mergePhoneEntries(results) {
  var merged = [],
    byName = {},
    byUrl = {},
    epg = "";
  for (var r = 0; r < results.length; r++) {
    if (!epg && results[r].epg) epg = results[r].epg;
    var entries = results[r].entries;
    for (var i = 0; i < entries.length; i++) {
      var item = entries[i],
        group = item.group || "在线频道",
        nameKey = canonicalPlaylistText(group) + "|" + canonicalPlaylistText(item.name),
        urlKey = canonicalPlaylistText(group) + "|" + canonicalPlaylistUrl(item.url),
        target = byName[nameKey] || byUrl[urlKey];
      if (!target) {
        target = {
          name: item.name,
          group: group,
          epgId: item.epgId || "",
          logoUrl: item.logoUrl || "",
          radio: !!item.radio,
          subtitleUrls: [],
          catchups: [],
          urls: []
        };
        merged.push(target);
        byName[nameKey] = target;
      }
      var duplicate = false;
      if (!target.logoUrl && item.logoUrl) target.logoUrl = item.logoUrl;
      if (item.radio) target.radio = true;
      var subtitles = item.subtitleUrls || [];
      for (var sub = 0; sub < subtitles.length; sub++)
        if (target.subtitleUrls.length < 16 && target.subtitleUrls.indexOf(subtitles[sub]) < 0) target.subtitleUrls.push(subtitles[sub]);
      for (var u = 0; u < target.urls.length; u++)
        if (canonicalPlaylistUrl(target.urls[u]) === canonicalPlaylistUrl(item.url)) {
          duplicate = true;
          break;
        }
      if (!duplicate) {target.urls.push(item.url);target.catchups.push(item.catchup || {});}
      byUrl[urlKey] = target;
    }
  }
  return { channels: merged, epg: epg };
}

function escapePlaylistAttribute(value) {
  return String(value || "")
    .replace(/"/g, "'")
    .replace(/[\r\n]/g, " ");
}

function buildMergedM3u(merged) {
  var selectedEpg = epgUrls.length ? String(epgUrls[0]).replace(/^\s+|\s+$/g, "") : "",
    epg = selectedEpg || merged.epg || "",
    lines = ["#EXTM3U" + (epg ? ' x-tvg-url="' + escapePlaylistAttribute(epg) + '"' : "")],
    groups = {};
  for (var i = 0; i < merged.channels.length; i++) {
    var item = merged.channels[i];
    groups[item.group] = true;
    for (var u = 0; u < item.urls.length; u++) {
      lines.push(
        '#EXTINF:-1 tvg-id="' +
          escapePlaylistAttribute(item.epgId) +
          '" tvg-name="' +
          escapePlaylistAttribute(item.name) +
          '" tvg-logo="' +
          escapePlaylistAttribute(item.logoUrl) +
          (item.radio ? '" radio="true' : '') +
          '" group-title="' +
          escapePlaylistAttribute(item.group) +
          '"' + playlistCatchupText((item.catchups || [])[u] || {}) + ',' +
          item.name.replace(/[\r\n]/g, " ")
      );
      var subtitles = item.subtitleUrls || [];
      for (var sub = 0; sub < subtitles.length; sub++) lines.push("#EXTVLCOPT:sub-file=" + subtitles[sub].replace(/[\r\n]/g, ""));
      lines.push(item.urls[u]);
    }
  }
  return {
    text: lines.join("\n") + "\n",
    groupCount: Object.keys(groups).length,
    channelCount: merged.channels.length,
    epg: epg
  };
}

function mergeAndPushPlaylistSources() {
  if (mergeBusy || playlistFileBusy) return;
  if (builtinOnlineHidden()) {
    toast("当前用户组配额为 0，无法刷新在线频道", true);
    return;
  }
  collapsePlaylistSourceEditors();
  renderPlaylistSources();
  var cleaned;
  try {
    epgUrls = cleanEpgUrls();
    cleaned = applySourceQuotaClient(cleanPlaylistSources());
  } catch (error) {
    toast(error.message, true);
    return;
  }
  playlistSources = cleaned;
  renderPlaylistSources();
  var enabled = [];
  for (var i = 0; i < cleaned.length; i++) if (cleaned[i].enabled) enabled.push(cleaned[i]);
  if (!enabled.length) {
    // An empty source list is a valid deletion, not a merge validation error.
    // Let the TV clear removed source caches and rebuild its built-in catalogue.
    mergeBusy = true;
    document.getElementById("mergeButton").disabled = true;
    setMergeUi("正在刷新电视", "保存频道来源设置", "working");
    api("/api/settings", {playlistSources: cleaned}, function(error, response) {
      mergeBusy = false;
      document.getElementById("mergeButton").disabled = false;
      if(error){setMergeUi("刷新失败", error.message, "");toast(error.message,true);renderPlaylistSources();return;}
      playlistSources=cleaned;
      channelBaseSources=channelSourceSnapshot(cleaned);
      saveChannelDraft();renderPlaylistSources();
      setMergeUi("频道列表已刷新", "已移除停用或删除的频道来源", "done");
      toast(cleaned.length?"已停用频道来源":"已删除全部自建频道来源");
      refresh();
    });
    return;
  }
  playlistSources = cleaned;
  mergeBusy = true;
  renderPlaylistSources();
  document.getElementById("mergeButton").disabled = true;
  setMergeUi("手机正在整理", "读取 0 / " + enabled.length + " 个来源", "working");
  var results = [],
    failures = [],
    warningCount = 0,
    firstWarning = "",
    index = 0,
    activeReads = 0,
    completedReads = 0;
  function finish(error) {
    if (error) {
      mergeBusy = false;
      document.getElementById("mergeButton").disabled = false;
      setMergeUi("刷新未完成", error.message || String(error), "");
      toast(error.message || String(error), true);
      renderPlaylistSources();
      return;
    }
    var sourcePlaylists = [];
    for (var sourceIndex = 0; sourceIndex < results.length; sourceIndex++) {
      var parsedSource = results[sourceIndex];
      sourcePlaylists.push({ id: parsedSource.sourceId,
        playlist: buildMergedM3u(mergePhoneEntries([parsedSource])).text });
    }
    var merged = mergePhoneEntries(results);
    if (!merged.channels.length) {
      finish(new Error("没有可刷新的频道，已保留电视频道列表" + (firstWarning ? "\n" + firstWarning : "")));
      return;
    }
    var built = buildMergedM3u(merged);
    var summary = built.groupCount + " 个分组 · " + built.channelCount + " 个频道";
    if (failures.length) summary += " · 跳过 " + failures.length + " 个失败来源";
    setMergeUi("正在刷新电视", summary, "working");
    api(
      "/api/playlist/merge",
      {
        sources: cleaned,
        sourcePlaylists: sourcePlaylists,
        playlist: built.text,
        mergedSourceCount: results.length
      },
      function (pushError, response) {
        mergeBusy = false;
        document.getElementById("mergeButton").disabled = false;
        if (pushError) {
          setMergeUi("刷新失败", pushError.message, "");
          toast(pushError.message, true);
          renderPlaylistSources();
          return;
        }
        channelBaseSources = channelSourceSnapshot(cleaned);
        function completed() {
          var detail = response.message || "电视频道列表已刷新";
          if (failures.length) detail += "；" + failures.length + " 个来源待重试";
          setMergeUi("频道列表已刷新", detail, "done");
          updateConfigStats(
            Number(response.groupCount) || built.groupCount,
            Number(response.channelCount) || built.channelCount
          );
          toast(detail + (warningCount ? "；已跳过 " + warningCount + " 条格式错误\n" + firstWarning : ""), warningCount > 0);
          setTimeout(refresh, 700);
        }
        var savedEpgUrls;
        try {
          savedEpgUrls = cleanEpgUrls();
        } catch (epgValidationError) {
          savedEpgUrls = epgUrls;
        }
        api("/api/settings", { epgUrls: savedEpgUrls }, function (epgError) {
          if (!epgError) channelBaseEpg = JSON.stringify(savedEpgUrls);
          completed();
        });
      }
    );
  }
  function next() {
    if (completedReads >= enabled.length) {
      results = results.filter(function (parsed) { return !!parsed; });
      finish(null);
      return;
    }
    setMergeUi("手机正在整理", "已完成 " + completedReads + " / "
      + enabled.length + " · 剩余 " + (enabled.length - completedReads) + " 个来源", "working");
    while (activeReads < 2 && index < enabled.length) readSource(index++);
  }
  function readSource(sourceIndex) {
    var source = enabled[sourceIndex];
    activeReads++;
    setSourceState(source, "手机正在读取…", "loading");
    setMergeUi(
      "手机正在整理",
      "已完成 " + completedReads + " / " + enabled.length + " · 正在读取：" + source.name,
      "working"
    );
    requestPlaylistText(source, function (error, text) {
      activeReads--;
      completedReads++;
      if (error) {
        failures.push(source.name);
        setSourceState(source, error.message, "bad");
        next();
        return;
      }
      try {
        var parsed = parsePlaylistOnPhone(text, source);
        parsed.sourceId = source.id;
        warningCount += parsed.warningCount;
        if (!firstWarning) firstWarning = parsed.firstWarning;
        if (parsed.entries.length) results[sourceIndex] = parsed;
        else failures.push(source.name);
        setSourceState(source, "已解析 " + parsed.entries.length + " 个频道"
          + (parsed.warningCount ? " · 跳过 " + parsed.warningCount + " 条格式错误" : ""),
          parsed.entries.length ? "good" : "bad");
      } catch (parseError) {
        if (!firstWarning) firstWarning = parseError.message;
        failures.push(source.name);
        setSourceState(source, parseError.message, "bad");
      }
      next();
    });
  }
  next();
}

function savePlaylistSources() {
  mergeAndPushPlaylistSources();
}

function renderEpgSources() {
  var list = document.getElementById("epgUrls");
  list.innerHTML = "";
  if (!epgUrls.length) {
    var empty = document.createElement("p");
    empty.className = "hint epg-empty";
    empty.textContent = "未添加地址，将使用频道源内的节目单。";
    list.appendChild(empty);
    return;
  }
  for (var i = 0; i < epgUrls.length; i++) {
    var row = document.createElement("div"),
      order = document.createElement("span"),
      input = document.createElement("input"),
      controls = document.createElement("div"),
      up = document.createElement("button"),
      down = document.createElement("button"),
      remove = document.createElement("button");
    row.className = "epg-source-row";
    order.className = "epg-source-order";
    order.textContent = String(i + 1);
    input.type = "url";
    input.inputMode = "url";
    input.placeholder = "https://example.com/epg.xml";
    input.value = epgUrls[i] || "";
    input._index = i;
    input.oninput = function () { epgUrls[this._index] = this.value; };
    controls.className = "epg-source-controls";
    up.type = down.type = remove.type = "button";
    up.textContent = "↑";
    down.textContent = "↓";
    remove.textContent = "删除";
    up.disabled = i === 0;
    down.disabled = i === epgUrls.length - 1;
    up._index = down._index = remove._index = i;
    up.onclick = function () { moveEpgSource(this._index, -1); };
    down.onclick = function () { moveEpgSource(this._index, 1); };
    remove.onclick = function () { removeEpgSource(this._index); };
    controls.appendChild(up);
    controls.appendChild(down);
    controls.appendChild(remove);
    row.appendChild(order);
    row.appendChild(input);
    row.appendChild(controls);
    list.appendChild(row);
  }
}

function addEpgSource(value) {
  if (epgUrls.length >= 8) {
    toast("最多添加 8 个节目单地址", true);
    return;
  }
  epgUrls.push(value || "");
  renderEpgSources();
  var inputs = document.getElementById("epgUrls").getElementsByTagName("input");
  if (inputs.length) inputs[inputs.length - 1].focus();
}

function moveEpgSource(index, offset) {
  var target = index + offset;
  if (index < 0 || target < 0 || index >= epgUrls.length || target >= epgUrls.length) return;
  var value = epgUrls[index];
  epgUrls[index] = epgUrls[target];
  epgUrls[target] = value;
  renderEpgSources();
}

function removeEpgSource(index) {
  epgUrls.splice(index, 1);
  renderEpgSources();
}

function cleanEpgUrls() {
  var cleaned = [], seen = {};
  for (var i = 0; i < epgUrls.length; i++) {
    var value = String(epgUrls[i] || "").replace(/^\s+|\s+$/g, "");
    if (!value) continue;
    var problem = playlistAddressProblem(value, true);
    if (problem) throw new Error("节目单地址 " + (i + 1) + "：" + problem);
    if (!seen[value]) {
      seen[value] = true;
      cleaned.push(value);
    }
  }
  return cleaned;
}

function useRecommendedEpg() {
  if (!recommendedEpg) {
    toast("推荐节目单地址不可用", true);
    return;
  }
  for (var i = 0; i < epgUrls.length; i++) {
    if (epgUrls[i] === recommendedEpg) {
      toast("推荐节目单已经添加");
      return;
    }
  }
  addEpgSource(recommendedEpg);
}

function saveEpg() {
  var values;
  try {
    values = cleanEpgUrls();
  } catch (validationError) {
    toast(validationError.message, true);
    return;
  }
  api("/api/settings", { epgUrls: values }, function (error) {
    if (error) {
      toast(error.message, true);
      return;
    }
    epgUrls = values;
    renderEpgSources();
    toast(values.length ? "节目单已保存，正在按顺序更新" : "已恢复自动选择节目单");
    channelBaseEpg = JSON.stringify(values);
    setTimeout(refresh, 500);
  });
}
function renderPageState() {
  if (mergeBusy || playlistFileBusy) return;
  saveChannelDraft();
  var draft = readChannelDraft();
  var s = state.settings;
  document.getElementById("epgEnabled").checked = s.epgEnabled !== false;
  document.getElementById("autoUpdateChannelList").checked = s.autoUpdateChannelList === true;
  playlistSources = JSON.parse(JSON.stringify(s.playlistSources || []));
  channelBaseSources = channelSourceSnapshot(playlistSources);
  var configuredEpgUrls = Array.isArray(s.epgUrls)
    ? s.epgUrls
    : s.epgUrl ? [s.epgUrl] : [];
  channelBaseEpg = JSON.stringify(configuredEpgUrls);
  if (s.mobileMergedPlaylist)
    for (var p = 0; p < playlistSources.length; p++)
      if (playlistSources[p].enabled !== false) {
        playlistSources[p]._status = "已包含在电视配置中";
        playlistSources[p]._kind = "good";
      }
  if (draft && draft.baseSources === channelBaseSources && Array.isArray(draft.sources)) {
    playlistSources = draft.sources;
  }
  renderPlaylistSources();
  playlistGroups = s.playlistGroups || [];
  updateMergedConfigStatsFromGroups();
  epgUrls = draft && draft.baseEpg === channelBaseEpg && Array.isArray(draft.epgUrls)
    ? draft.epgUrls
    : configuredEpgUrls.slice(0);
  renderEpgSources();
  recommended = s.recommendedPlaylistUrl;
  recommendedSources = s.recommendedPlaylistSources || [];
  recommendedEpg = s.recommendedEpgUrl || "";
  channelPageRendered = true;
}
window.addEventListener("pagehide", saveChannelDraft, false);
window.addEventListener(
  "beforeunload",
  function (event) {
    saveChannelDraft();
    if (mergeBusy || playlistFileBusy) {
      event.preventDefault();
      event.returnValue = "正在整理频道，离开会中断刷新";
      return event.returnValue;
    }
  },
  false
);
// ============ 论坛账号：配额提示 + 备份/同步 ============
var forumPerms = null;
function loadForumInfo() {
  api("/api/settings", { forumInfo: true }, function (error, result) {
    if (error || !result || !result.forum) return;
    forumPerms = result.forum;
    renderForumUi();
  });
}
function renderForumUi() {
  var note = document.getElementById("forumQuotaNote");
  var actions = document.getElementById("forumSyncActions");
  if (!note || !actions) return;
  if (!forumPerms || !forumPerms.loggedIn) {
    note.style.display = "none";
    actions.style.display = "none";
    return;
  }
  note.style.display = "";
  var quota = forumPerms.maxSources < 0
    ? "不限"
    : forumPerms.maxSources === 0
      ? "在线源全部停用"
      : forumPerms.maxSources === 1
        ? "仅内置在线源"
        : "共 " + forumPerms.maxSources + " 个在线源（含内置）";
  note.textContent = "论坛账号：" + forumPerms.username + "（"
    + forumPerms.grouptitle + "）· 在线源配额：" + quota;
  actions.style.display = (forumPerms.canBackup || forumPerms.canSync) ? "" : "none";
  var hideOnlineAdd = forumPerms.maxSources >= 0 && forumPerms.maxSources <= 1;
  var zeroQuota = forumPerms.maxSources === 0;
  var mergeButton = document.getElementById("mergeButton");
  if (mergeButton && !mergeBusy) {
    mergeButton.disabled = zeroQuota;
    mergeButton.title = zeroQuota ? "当前用户组配额为 0，无法刷新在线频道" : "";
  }
  var addButton = document.getElementById("addOnlineSourceButton");
  var recButton = document.getElementById("addRecommendedSourceButton");
  if (addButton) addButton.style.display = hideOnlineAdd ? "none" : "";
  if (recButton) recButton.style.display = hideOnlineAdd ? "none" : "";
  if (channelPageRendered) renderPlaylistSources();
}
function isLocalLocationJs(location) {
  var value = (location || "").trim().toLowerCase();
  return value.indexOf("file://") === 0 || value.indexOf("content://") === 0
    || value.indexOf("/") === 0;
}
// 与电视端同一配额规则：超出部分内置停用、自定义删除，在手机合并前先裁剪
function applySourceQuotaClient(list) {
  if (!forumPerms || !forumPerms.loggedIn) return list;
  var limit = forumPerms.maxSources;
  if (limit < 0) return list;
  var builtin = [], custom = [];
  for (var i = 0; i < list.length; i++) {
    var source = list[i];
    if (!source || source.enabled === false) continue;
    if (isLocalLocationJs(source.location)) continue;
    (source.id === "default-online" ? builtin : custom).push(i);
  }
  var total = builtin.length + custom.length;
  if (total <= limit) return list;
  var disabled = {}, removed = {};
  var keepBuiltin = Math.min(limit, builtin.length);
  for (var b = keepBuiltin; b < builtin.length; b++) disabled[builtin[b]] = true;
  var keepCustom = Math.max(0, limit - keepBuiltin);
  for (var c = keepCustom; c < custom.length; c++) removed[custom[c]] = true;
  var out = [];
  for (var m = 0; m < list.length; m++) {
    if (removed[m]) continue;
    if (disabled[m]) {
      var copy = {};
      for (var key in list[m]) if (Object.prototype.hasOwnProperty.call(list[m], key)) copy[key] = list[m][key];
      copy.enabled = false;
      out.push(copy);
    } else out.push(list[m]);
  }
  var notes = [];
  if (Object.keys(disabled).length) notes.push("内置在线源已停用");
  if (Object.keys(removed).length) notes.push(Object.keys(removed).length + " 个超出配额的源已删除");
  if (notes.length) toast("用户组配额限制：" + notes.join("，"), true);
  return out;
}
function forumBackupConfig() {
  if (forumPerms && !forumPerms.canBackup) { toast("当前用户组不允许备份", true); return; }
  api("/api/settings", { forumBackup: true }, function (error, result) {
    if (error) { toast(error.message, true); return; }
    toast((result && result.message) || "配置已备份");
  });
}
function forumRestoreConfig() {
  if (forumPerms && !forumPerms.canSync) { toast("当前用户组不允许同步", true); return; }
  if (!window.confirm("将用论坛服务器上的备份覆盖当前频道配置，继续？")) return;
  api("/api/settings", { forumRestore: true }, function (error, result) {
    if (error) { toast(error.message, true); return; }
    toast((result && result.message) || "已同步");
    setTimeout(refresh, 800);
  });
}
function forumLogout() {
  if (!window.confirm("退出论坛登录后将无法打开频道列表，确定退出？")) return;
  api("/api/settings", { forumLogout: true }, function (error, result) {
    if (error) { toast(error.message, true); return; }
    forumPerms = null;
    toast((result && result.message) || "已退出登录");
  });
}
loadForumInfo();
startPage();
