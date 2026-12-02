package com.highlightrecorder.upload

/**
 * Dft-I12-02:由 DataStore 回灌的文本框「显示哪个文本」的纯决策函数(不依赖 Compose)。
 *
 * DataStore 写入是异步的,回灌值会滞后于击键。若 TextField 直接绑定持久化值,
 * 滞后的中间值会覆盖 Compose 的编辑缓冲,造成丢字、错位、删除删不干净。
 *
 * @param persisted DataStore 当前回灌值(保存时已 trim,见 [UploadSettingsRepository.update])
 * @param draft 本地草稿;null 表示没有未提交的编辑
 * @param focused 输入框当前是否持有焦点
 * @return 聚焦且存在草稿时显示草稿,否则显示持久化值
 */
fun echoedFieldText(persisted: String, draft: String?, focused: Boolean): String =
    if (focused && draft != null) draft else persisted

/**
 * 服务器地址框是否展示错误态/错误提示——基于**显示中的文本**,而不是滞后的持久化值,
 * 避免用户输入完整合法地址后红框多闪一下。空文本不显示错误(与既有 UI 语义一致)。
 */
fun showServerUrlError(shown: String): Boolean =
    shown.isNotEmpty() && BaseUrlValidator.validate(shown) == null
