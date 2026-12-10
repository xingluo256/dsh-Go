import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../common/brief_notice.dart';
import '../shell/page_frame.dart';
import 'settings_widgets.dart';

/// 用户自己挂的 MCP 服务器：写进 guest 的一个 `--patch` overlay，引擎启动时加载。
///
/// 两种传输：`stdio`（command + args）和 `http`（Streamable HTTP，IDA 的 MCP 服务走这条）。
/// 名字即命名空间，模型看到的是 `mcp__<名字>__工具`。改完要重启引擎才生效。
class McpServersPage extends ConsumerStatefulWidget {
  const McpServersPage({super.key});

  @override
  ConsumerState<McpServersPage> createState() => _McpServersPageState();
}

class _McpServersPageState extends ConsumerState<McpServersPage> {
  List<McpServerEntry>? _rows;
  McpServerEntry? _ida;
  bool _busy = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  String _t(String zh, String en) =>
      Localizations.localeOf(context).languageCode == 'en' ? en : zh;

  Future<void> _load() async {
    try {
      final list = await ref.read(runtimeBridgeProvider).mcpServers();
      if (!mounted) return;
      setState(() {
        _rows = list.servers;
        _ida = list.ida;
      });
    } catch (_) {
      if (mounted) setState(() => _rows = const []);
    }
  }

  Future<void> _save(List<McpServerEntry> rows) async {
    setState(() => _busy = true);
    try {
      await ref.read(runtimeBridgeProvider).setMcpServers(rows);
      if (!mounted) return;
      setState(() => _rows = rows);
      showBriefNotice(context, _t('已保存，下次启动引擎生效', 'Saved; takes effect on the next engine start'));
    } catch (error) {
      if (mounted) showBriefNotice(context, _t('保存失败：$error', 'Save failed: $error'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _add() async {
    final entry = await showDialog<McpServerEntry>(
      context: context,
      builder: (_) => _McpEditDialog(existing: null),
    );
    if (entry == null) return;
    final rows = [...?_rows];
    if (rows.any((r) => r.name == entry.name)) {
      if (mounted) showBriefNotice(context, _t('名字重复了：${entry.name}', 'Duplicate name: ${entry.name}'));
      return;
    }
    await _save([...rows, entry]);
  }

  Future<void> _edit(int index) async {
    final rows = [...?_rows];
    final entry = await showDialog<McpServerEntry>(
      context: context,
      builder: (_) => _McpEditDialog(existing: rows[index]),
    );
    if (entry == null) return;
    rows[index] = entry;
    await _save(rows);
  }

  Future<void> _remove(int index) async {
    final rows = [...?_rows]..removeAt(index);
    await _save(rows);
  }

  Future<void> _toggle(int index, bool on) async {
    final rows = [...?_rows];
    rows[index] = rows[index].copyWith(enabled: on);
    await _save(rows);
  }

  Future<void> _addIda() async {
    final ida = _ida ??
        const McpServerEntry(name: 'ida', transport: 'http', url: 'http://127.0.0.1:13337/mcp', timeoutMs: 300000);
    final rows = [...?_rows];
    if (rows.any((r) => r.name == ida.name)) {
      if (mounted) showBriefNotice(context, _t('已经有 ida 这条了', 'An ida entry already exists'));
      return;
    }
    await _save([...rows, ida]);
  }

  @override
  Widget build(BuildContext context) {
    final rows = _rows;
    return AppPage.list(
      title: context.l10n.mcpServersTitle,
      actions: [
        IconButton(
          tooltip: _t('添加', 'Add'),
          onPressed: _busy ? null : _add,
          icon: const Icon(Icons.add),
        ),
      ],
      children: [
        SettingsSection(
          title: _t('服务器', 'Servers'),
          footer: Text(
            _t(
              '改完要重启引擎。连不上不会拖垮整个引擎（failOnStartupError 已关），引擎日志里有 '
              'mcp-client(<名字>) 那一行可以看结果。',
              'Restart the engine after changes. A server that fails does not take the engine down '
              '(failOnStartupError is off); look for the mcp-client(<name>) line in the engine log.',
            ),
          ),
          children: [
            if (rows == null)
              SettingsTile(
                tinted: false,
                title: _t('读取中…', 'Loading…'),
                chevron: false,
              )
            else if (rows.isEmpty)
              SettingsTile(
                tinted: false,
                title: _t('还没有服务器', 'No servers yet'),
                subtitle: _t('点右上角 + 添加，或直接用下面的 IDA 模板', 'Use + above, or the IDA template below'),
                chevron: false,
              )
            else
              for (var i = 0; i < rows.length; i++)
                SettingsTile(
                  tinted: false,
                  title: rows[i].name,
                  subtitle: rows[i].transport == 'http'
                      ? rows[i].url
                      : [rows[i].command, ...rows[i].args].where((s) => s.isNotEmpty).join(' '),
                  chevron: false,
                  trailing: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Switch(
                        value: rows[i].enabled,
                        onChanged: _busy ? null : (v) => _toggle(i, v),
                      ),
                      IconButton(
                        tooltip: _t('删除', 'Delete'),
                        onPressed: _busy ? null : () => _remove(i),
                        icon: const Icon(Icons.delete_outline),
                      ),
                    ],
                  ),
                  onTap: _busy ? null : () => _edit(i),
                ),
          ],
        ),
        SettingsSection(
          title: 'IDA',
          footer: Text(
            _t(
              'IDA 的 MCP 服务要在同一个 guest 里监听 loopback（默认 13337）。先把它起起来再开引擎，'
              '否则第一次连接会失败——引擎不会因此停下。',
              'IDA MCP must listen on loopback inside the same guest (13337 by default). Start it before '
              'the engine, or the first connect fails without stopping the engine.',
            ),
          ),
          children: [
            SettingsTile(
              tinted: false,
              title: _t('加一条 IDA', 'Add IDA'),
              subtitle: _ida == null
                  ? 'http://127.0.0.1:13337/mcp'
                  : _t('模板：${_ida!.url}', 'Template: ${_ida!.url}'),
              onTap: _busy ? null : _addIda,
            ),
          ],
        ),
      ],
    );
  }
}

/// 一条服务器的表单：名字、传输、目标、超时。
class _McpEditDialog extends StatefulWidget {
  const _McpEditDialog({this.existing});

  final McpServerEntry? existing;

  @override
  State<_McpEditDialog> createState() => _McpEditDialogState();
}

class _McpEditDialogState extends State<_McpEditDialog> {
  late final TextEditingController _name;
  late final TextEditingController _command;
  late final TextEditingController _args;
  late final TextEditingController _url;
  late final TextEditingController _timeout;
  late String _transport;

  @override
  void initState() {
    super.initState();
    final e = widget.existing;
    _name = TextEditingController(text: e?.name ?? '');
    _command = TextEditingController(text: e?.command ?? '');
    _args = TextEditingController(text: e?.args.join(' ') ?? '');
    _url = TextEditingController(text: e?.url ?? 'http://127.0.0.1:13337/mcp');
    _transport = e?.transport ?? 'http';
    _timeout = TextEditingController(text: '${((e?.timeoutMs ?? 300000) / 1000).round()}');
  }

  @override
  void dispose() {
    _name.dispose();
    _command.dispose();
    _args.dispose();
    _url.dispose();
    _timeout.dispose();
    super.dispose();
  }

  String _t(String zh, String en) =>
      Localizations.localeOf(context).languageCode == 'en' ? en : zh;

  void _submit() {
    final name = _name.text.trim();
    if (!RegExp(r'^[A-Za-z0-9_-]{1,32}$').hasMatch(name)) return;
    final seconds = int.tryParse(_timeout.text.trim()) ?? 300;
    final entry = McpServerEntry(
      name: name,
      transport: _transport,
      command: _command.text.trim(),
      args: _args.text
          .split(RegExp(r'\s+'))
          .where((s) => s.isNotEmpty)
          .toList(),
      url: _url.text.trim(),
      enabled: widget.existing?.enabled ?? true,
      timeoutMs: (seconds * 1000).clamp(5000, 660000).toInt(),
    );
    if (_transport == 'stdio' && entry.command.isEmpty) return;
    if (_transport == 'http' && !entry.url.startsWith('http')) return;
    Navigator.of(context).pop(entry);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: Text(widget.existing == null ? _t('添加 MCP 服务器', 'Add MCP server') : _t('编辑 MCP 服务器', 'Edit MCP server')),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            TextField(
              controller: _name,
              decoration: InputDecoration(
                labelText: _t('名字（模型看到 mcp__名字__工具）', 'Name (model sees mcp__name__tool)'),
                border: const OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 12),
            DropdownButtonFormField<String>(
              initialValue: _transport,
              decoration: InputDecoration(
                labelText: _t('传输', 'Transport'),
                border: const OutlineInputBorder(),
              ),
              items: [
                DropdownMenuItem(value: 'http', child: Text(_t('streamable-http', 'streamable-http'))),
                DropdownMenuItem(value: 'stdio', child: Text('stdio')),
              ],
              onChanged: (v) => setState(() => _transport = v ?? 'http'),
            ),
            const SizedBox(height: 12),
            if (_transport == 'http')
              TextField(
                controller: _url,
                decoration: InputDecoration(
                  labelText: _t('地址（含 /mcp）', 'URL (with /mcp)'),
                  border: const OutlineInputBorder(),
                ),
              )
            else ...[
              TextField(
                controller: _command,
                decoration: InputDecoration(
                  labelText: _t('命令', 'Command'),
                  border: const OutlineInputBorder(),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _args,
                decoration: InputDecoration(
                  labelText: _t('参数（空格分隔）', 'Arguments (space separated)'),
                  border: const OutlineInputBorder(),
                ),
              ),
            ],
            const SizedBox(height: 12),
            TextField(
              controller: _timeout,
              keyboardType: TextInputType.number,
              decoration: InputDecoration(
                labelText: _t('单次工具调用超时（秒）', 'Tool-call timeout (seconds)'),
                border: const OutlineInputBorder(),
              ),
            ),
          ],
        ),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: Text(_t('取消', 'Cancel'))),
        FilledButton(onPressed: _submit, child: Text(_t('保存', 'Save'))),
      ],
    );
  }
}