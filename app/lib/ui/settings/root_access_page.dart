import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../common/brief_notice.dart';
import '../shell/page_frame.dart';
import 'settings_widgets.dart';

/// Root 权限：三档（关 / 自动 / 自定义 su 模板）、chroot 启动、以及手机操控的 root 注入。
///
/// 三件事都在本机跑，跟无障碍没关系：chroot 只是换一种进入 Linux 的方式；root 注入让点击、
/// 滑动、输入、返回这些“动作”走 uid 0 的 `input`。识别（读屏树、截图）仍然是无障碍的活，
/// 所以这里是「除识别以外不用无障碍」。
class RootAccessPage extends ConsumerStatefulWidget {
  const RootAccessPage({super.key});

  @override
  ConsumerState<RootAccessPage> createState() => _RootAccessPageState();
}

class _RootAccessPageState extends ConsumerState<RootAccessPage> {
  RootProbe? _probe;
  bool _busy = false;
  final _template = TextEditingController();

  @override
  void initState() {
    super.initState();
    _refresh();
  }

  @override
  void dispose() {
    _template.dispose();
    super.dispose();
  }

  String _t(String zh, String en) =>
      Localizations.localeOf(context).languageCode == 'en' ? en : zh;

  Future<void> _refresh() async {
    try {
      final probe = await ref.read(runtimeBridgeProvider).rootProbe();
      if (!mounted) return;
      setState(() {
        _probe = probe;
        if (_template.text.isEmpty) _template.text = probe.template;
      });
    } catch (_) {
      // 老宿主没有这些方法：页面照常显示开关，探测结果留空。
    }
  }

  Future<void> _reprobe() async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      final probe = await ref.read(runtimeBridgeProvider).reprobeRoot();
      if (!mounted) return;
      setState(() {
        _probe = probe;
        if (_template.text.isEmpty) _template.text = probe.template;
      });
    } catch (_) {
      if (mounted) showBriefNotice(context, _t('检测失败', 'Probe failed'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _setMode(String mode) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      final probe = await ref.read(runtimeBridgeProvider).setRootAccess(
            mode: mode,
            template: mode == 'custom' ? _template.text.trim() : null,
          );
      if (!mounted) return;
      setState(() => _probe = probe);
    } catch (error) {
      if (mounted) showBriefNotice(context, _t('保存失败：$error', 'Save failed: $error'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _setChroot(bool value) async {
    setState(() => _busy = true);
    try {
      await ref.read(runtimeBridgeProvider).setChrootEngine(value);
      await _refresh();
    } catch (error) {
      if (mounted) {
        showBriefNotice(context, _t('改不了启动方式：$error', 'Cannot change launch: $error'));
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _setFullDevice(bool value) async {
    setState(() => _busy = true);
    try {
      await ref.read(runtimeBridgeProvider).setFullDevice(value);
    } catch (error) {
      if (mounted) showBriefNotice(context, _t('改不了：$error', 'Cannot change: $error'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _setRootInput(bool value) async {
    setState(() => _busy = true);
    try {
      await ref.read(runtimeBridgeProvider).setRootInput(value);
    } catch (error) {
      if (mounted) showBriefNotice(context, _t('改不了：$error', 'Cannot change: $error'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Widget _modeRow(String mode, String zh, String en, String hint) {
    final probe = _probe;
    final selected = (probe?.mode ?? 'off') == mode;
    return SettingsTile(
      tinted: false,
      title: _t(zh, en),
      subtitle: hint,
      trailing: selected ? Icon(Icons.check, color: Theme.of(context).colorScheme.primary) : null,
      chevron: false,
      onTap: _busy ? null : () => _setMode(mode),
    );
  }

  @override
  Widget build(BuildContext context) {
    final status = ref.watch(localRuntimeProvider).status;
    final probe = _probe;
    final running = status.phase.isBusy || status.phase == RuntimePhase.running;
    return AppPage.list(
      title: context.l10n.rootAccessTitle,
      children: [
        SettingsSection(
          title: _t('权限档位', 'Access level'),
          footer: Text(
            _t(
              '自动：直接 su，拿不到就退回免 Root。自定义：按你写的模板执行，{cmd} 或 \$CMD 交给命令。',
              'Auto: run su; if it fails, stay unrooted. Custom: run your own template, {cmd} or \$CMD is replaced by the command.',
            ),
          ),
          children: [
            _modeRow('off', '关闭', 'Off', _t('只用 PRoot，免 Root', 'PRoot only, no root')),
            _modeRow(
              'auto',
              '自动（su）',
              'Auto (su)',
              _t('启动时先试 su -c，拿到 uid 0 才算成功', 'Tries su -c at start; only counts when it reaches uid 0'),
            ),
            _modeRow(
              'custom',
              '自定义模板',
              'Custom template',
              _t('root 命令由你定，比如 su -c {cmd} 或 sudo sh -c {cmd}', 'Your own root command, e.g. su -c {cmd}'),
            ),
            if ((probe?.mode ?? 'off') == 'custom')
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 4, 16, 12),
                child: TextField(
                  controller: _template,
                  minLines: 1,
                  maxLines: 3,
                  decoration: InputDecoration(
                    labelText: _t('模板（{cmd} 会被替换成实际命令）', 'Template ({cmd} is replaced)'),
                    hintText: 'su -c {cmd}',
                    border: const OutlineInputBorder(),
                  ),
                  onSubmitted: (_) => _setMode('custom'),
                ),
              ),
            SettingsTile(
              tinted: false,
              title: _t('检测结果', 'Probe result'),
              subtitle: _detailText(probe),
              value: Text(probe?.available == true ? _t('可用', 'OK') : _t('不可用', 'No')),
            ),
            SettingsTile(
              tinted: false,
              title: _t('重新检测', 'Probe again'),
              subtitle: _t('再跑一次 su，确认 uid 0 拿不拿得到', 'Runs su again to confirm uid 0'),
              onTap: _busy ? null : _reprobe,
            ),
          ],
        ),
        SettingsSection(
          title: _t('启动方式', 'Launch method'),
          footer: Text(
            _t(
              'chroot 用 uid 0 直接进入同一个 Linux 树，没有 PRoot 的 ptrace 转换；启动时 unrouted，退出还原挂载。识别与分析都照旧。',
              'chroot enters the same Linux tree as uid 0 with no PRoot ptrace; mounts are undone on exit. Reading and analysing stay unchanged.',
            ),
          ),
          children: [
            SettingsSwitchTile(
              title: 'chroot',
              subtitle: !status.chrootEngineAvailable && !status.chrootEngineEnabled
                  ? _t('需要 root，且宿主有 chroot 或 busybox', 'Needs root and a host chroot or busybox')
                  : status.chrootHolders > 0 && !running
                  ? _t('还有 ${status.chrootHolders} 个旧进程占着树，下次启动会先清掉', '${status.chrootHolders} old process(es) still hold the tree; the next start clears them')
                  : running
                  ? _t('先停引擎再改', 'Stop the engine first')
                  : _t('开 root 后再开这个；它优先于 tawcroot 与 Direct', 'Turn this on after root; it outranks tawcroot and Direct'),
              value: status.chrootEngineEnabled,
              onChanged: _busy || running ? null : _setChroot,
            ),
            SettingsSwitchTile(
              title: _t('挂载整个设备', 'Mount the whole device'),
              subtitle: !status.chrootEngineEnabled
                  ? _t('先开上面的 chroot；它只在 chroot 树里生效', 'Turn chroot on first; this only applies to the chroot tree')
                  : running
                  ? _t('先停引擎再改', 'Stop the engine first')
                  : status.fullDeviceEnabled
                  ? _t('/data、/storage、/mnt、/vendor、/product、/odm、/metadata 都挂进去了，能看到和改动全盘', '/data, /storage, /mnt, /vendor, /product, /odm and /metadata are mounted: every path is visible and writable')
                  : _t('只挂 /sdcard 和 /storage；打开后 /data 里的其他应用数据也能读写', 'Only /sdcard and /storage are mounted; turn this on to reach other apps\' data under /data'),
              value: status.fullDeviceEnabled,
              onChanged: _busy || running || !status.chrootEngineEnabled ? null : _setFullDevice,
            ),
          ],
        ),
        SettingsSection(
          title: _t('手机操控', 'Phone control'),
          footer: Text(
            _t(
              '开着时：点击、滑动、文本、返回/主页/最近任务都由 uid 0 的 input 发，不再经过无障碍服务。'
              '识别（元素树、截图、OCR）仍然需要无障碍，所以「识别」这一段没有替代。',
              'When on: taps, swipes, text and Back/Home/Recents are sent by uid 0 through input, not the accessibility service. '
              'Reading (element tree, screenshots, OCR) still needs accessibility, so recognition has no substitute.',
            ),
          ),
          children: [
            SettingsSwitchTile(
              title: _t('动作走 root 注入', 'Actions via root input'),
              subtitle: !status.rootInputAvailable && status.rootInputEnabled
                  ? _t('root 现在不可用：先在上面拿到 uid 0', 'Root is not usable right now: get uid 0 above')
                  : _t('不申请无障碍也能点、能滑、能输入；识别另算', 'Tap, swipe and type without the accessibility service'),
              value: status.rootInputEnabled,
              onChanged: _busy ? null : _setRootInput,
            ),
          ],
        ),
      ],
    );
  }

  String _detailText(RootProbe? probe) {
    if (probe == null) return _t('未知（还没读过）', 'Unknown (not read yet)');
    return switch (probe.detail) {
      'ok' => _t('uid 0 已拿到', 'uid 0 reached'),
      'off' => _t('没开 root', 'Root is off'),
      'notRooted' => _t('这台机器没有 su', 'No su on this device'),
      'denied' => _t('su 被拒绝', 'su was denied'),
      'timeout' => _t('su 没回应', 'su did not answer'),
      'noCommand' => _t('root 命令找不到', 'Root command not found'),
      'badTemplate' => _t('模板里没有 {cmd} 或 \$CMD', 'Template has no {cmd} or \$CMD'),
      _ => probe.detail,
    };
  }
}