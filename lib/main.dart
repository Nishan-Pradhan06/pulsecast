import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

void main() {
  runApp(const PulseCastApp());
}

class PulseCastApp extends StatelessWidget {
  const PulseCastApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'PulseCast',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        useMaterial3: true,
        colorSchemeSeed: const Color(0xFF00BFA5),
        brightness: Brightness.dark,
      ),
      home: const PulseCastHomePage(),
    );
  }
}

class PulseCastHomePage extends StatefulWidget {
  const PulseCastHomePage({super.key});

  @override
  State<PulseCastHomePage> createState() => _PulseCastHomePageState();
}

class _PulseCastHomePageState extends State<PulseCastHomePage> {
  static const _control = MethodChannel('com.pulsecast.app/control');
  static const _statusChannel = EventChannel('com.pulsecast.app/status');

  StreamSubscription<dynamic>? _statusSub;

  // Stream settings
  bool _is1080p = false;
  int _fps = 60;
  double _bitrateMbps = 8.0;
  String _codec = 'h264'; // h264 | hevc
  String _orientation = 'auto'; // auto | landscape | portrait
  bool _gameAudio = true;
  bool _micAudio = true;
  bool _roundBuffer = false;
  bool _privacyShield = true;
  bool _thermalGuard = true;

  // Live telemetry from native Service
  String _state = 'idle';
  int _liveFps = 0;
  int _droppedFrames = 0;
  bool _clientConnected = false;
  bool _audioMutedWarning = false;
  bool _thermalWarning = false;
  String _warningMessage = '';

  bool get _isActive => _state != 'idle';
  bool get _isPaused => _state == 'paused';

  @override
  void initState() {
    super.initState();
    _statusSub = _statusChannel.receiveBroadcastStream().listen((event) {
      if (event is! Map) return;
      final savedPath = event['roundSavedPath'] as String? ?? '';
      if (savedPath.isNotEmpty && mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('Saved round: $savedPath')),
        );
      }
      setState(() {
        _state = event['state'] as String? ?? 'idle';
        _liveFps = (event['fps'] as num?)?.toInt() ?? 0;
        _droppedFrames = (event['droppedFrames'] as num?)?.toInt() ?? 0;
        _clientConnected = event['clientConnected'] as bool? ?? false;
        _audioMutedWarning = event['audioMutedWarning'] as bool? ?? false;
        _thermalWarning = event['thermalWarning'] as bool? ?? false;
        _warningMessage = event['warningMessage'] as String? ?? '';
      });
    });
  }

  @override
  void dispose() {
    _statusSub?.cancel();
    super.dispose();
  }

  Future<void> _toggleStream() async {
    if (_isActive) {
      await _control.invokeMethod('stopStream');
    } else {
      await _control.invokeMethod('startStream', {
        'width': _is1080p ? 1920 : 1280,
        'height': _is1080p ? 1080 : 720,
        'fps': _fps,
        'bitrateBps': (_bitrateMbps * 1000000).round(),
        'codec': _codec,
        'orientation': _orientation,
        'gameAudio': _gameAudio,
        'micAudio': _micAudio,
        'roundBuffer': _roundBuffer,
        'privacyShield': _privacyShield,
        'thermalGuard': _thermalGuard,
      });
    }
  }

  Future<void> _saveRound() async {
    await _control.invokeMethod('saveRound');
  }

  Future<void> _togglePause() async {
    await _control.invokeMethod(_isPaused ? 'resumeStream' : 'pauseStream');
  }

  @override
  Widget build(BuildContext context) {
    final cs = Theme.of(context).colorScheme;

    return Scaffold(
      appBar: AppBar(
        title: const Text('PulseCast Pro'),
        actions: [
          Padding(
            padding: const EdgeInsets.only(right: 16),
            child: Chip(
              label: Text(
                _isPaused
                    ? 'PAUSED'
                    : _clientConnected
                        ? 'LIVE'
                        : _isActive
                            ? 'WAIT PC'
                            : 'IDLE',
                style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600),
              ),
              backgroundColor: _isPaused
                  ? cs.secondaryContainer
                  : _clientConnected
                      ? cs.primaryContainer
                      : _isActive
                          ? cs.tertiaryContainer
                          : cs.surfaceContainerHighest,
            ),
          ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Card(
            child: Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
              child: Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  _StatItem(label: 'FPS', value: '$_liveFps'),
                  _StatItem(label: 'Dropped', value: '$_droppedFrames'),
                  const _StatItem(label: 'Port', value: '127.0.0.1:27183'),
                ],
              ),
            ),
          ),
          if (_warningMessage.isNotEmpty) ...[
            const SizedBox(height: 10),
            Container(
              padding: const EdgeInsets.all(12),
              decoration: BoxDecoration(
                color: _thermalWarning ? cs.tertiaryContainer : cs.errorContainer,
                borderRadius: BorderRadius.circular(12),
              ),
              child: Row(
                children: [
                  Icon(
                    _thermalWarning
                        ? Icons.thermostat
                        : _audioMutedWarning
                            ? Icons.volume_off
                            : Icons.warning_amber_rounded,
                    color: _thermalWarning ? cs.onTertiaryContainer : cs.onErrorContainer,
                  ),
                  const SizedBox(width: 10),
                  Expanded(
                    child: Text(
                      _warningMessage,
                      style: TextStyle(
                        color: _thermalWarning ? cs.onTertiaryContainer : cs.onErrorContainer,
                        fontSize: 13,
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ],
          const SizedBox(height: 16),
          Text('Video Encoder & Framerate', style: Theme.of(context).textTheme.titleSmall),
          const SizedBox(height: 8),
          Row(
            children: [
              Expanded(
                child: SegmentedButton<bool>(
                  segments: const [
                    ButtonSegment(value: false, label: Text('720p')),
                    ButtonSegment(value: true, label: Text('1080p')),
                  ],
                  selected: {_is1080p},
                  onSelectionChanged: _isActive ? null : (s) => setState(() => _is1080p = s.first),
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: SegmentedButton<String>(
                  segments: const [
                    ButtonSegment(value: 'h264', label: Text('H.264')),
                    ButtonSegment(value: 'hevc', label: Text('HEVC')),
                  ],
                  selected: {_codec},
                  onSelectionChanged: _isActive ? null : (s) => setState(() => _codec = s.first),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          SegmentedButton<int>(
            segments: const [
              ButtonSegment(value: 30, label: Text('30 FPS')),
              ButtonSegment(value: 60, label: Text('60 FPS')),
              ButtonSegment(value: 120, label: Text('120 FPS')),
            ],
            selected: {_fps},
            onSelectionChanged: _isActive ? null : (s) => setState(() => _fps = s.first),
          ),
          const SizedBox(height: 10),
          SegmentedButton<String>(
            segments: const [
              ButtonSegment(value: 'auto', label: Text('Auto Rotate')),
              ButtonSegment(value: 'landscape', label: Text('Landscape')),
              ButtonSegment(value: 'portrait', label: Text('Portrait')),
            ],
            selected: {_orientation},
            onSelectionChanged: _isActive ? null : (s) => setState(() => _orientation = s.first),
          ),
          const SizedBox(height: 12),
          Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              const Text('Bitrate (CBR)'),
              Text('${_bitrateMbps.toStringAsFixed(0)} Mbps'),
            ],
          ),
          Slider(
            value: _bitrateMbps,
            min: 4,
            max: 12,
            divisions: 8,
            label: '${_bitrateMbps.toStringAsFixed(0)} Mbps',
            onChanged: _isActive ? null : (v) => setState(() => _bitrateMbps = v),
          ),
          const Divider(height: 24),
          Text('Dual Audio (Earphone-Safe)', style: Theme.of(context).textTheme.titleSmall),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('Internal Game Audio'),
            subtitle: const Text('AudioPlaybackCapture • 48kHz Stereo'),
            value: _gameAudio,
            onChanged: _isActive ? null : (v) => setState(() => _gameAudio = v),
          ),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('Phone Mic Audio'),
            subtitle: const Text('Separate Voice Track • 48kHz Mono'),
            value: _micAudio,
            onChanged: _isActive ? null : (v) => setState(() => _micAudio = v),
          ),
          const Divider(height: 24),
          Text('Pro Protection & Clips', style: Theme.of(context).textTheme.titleSmall),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('Privacy Shield'),
            subtitle: const Text('Auto-pause stream when screen is locked'),
            value: _privacyShield,
            onChanged: _isActive ? null : (v) => setState(() => _privacyShield = v),
          ),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('Thermal Guard'),
            subtitle: const Text('Auto step-down bitrate if device gets hot'),
            value: _thermalGuard,
            onChanged: _isActive ? null : (v) => setState(() => _thermalGuard = v),
          ),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('Last Round Buffer (60s)'),
            subtitle: const Text('Keep encoded ring buffer for instant MP4 save'),
            value: _roundBuffer,
            onChanged: _isActive ? null : (v) => setState(() => _roundBuffer = v),
          ),
          if (_roundBuffer)
            OutlinedButton.icon(
              onPressed: _isActive ? _saveRound : null,
              icon: const Icon(Icons.save_alt),
              label: const Text('Save Last Round (.mp4)'),
            ),
          const SizedBox(height: 24),
          if (_isActive) ...[
            OutlinedButton.icon(
              onPressed: _togglePause,
              style: OutlinedButton.styleFrom(
                minimumSize: const Size.fromHeight(48),
              ),
              icon: Icon(_isPaused ? Icons.play_arrow : Icons.pause),
              label: Text(_isPaused ? 'Resume Stream' : 'Pause Stream'),
            ),
            const SizedBox(height: 10),
          ],
          FilledButton.icon(
            onPressed: _toggleStream,
            style: FilledButton.styleFrom(
              minimumSize: const Size.fromHeight(52),
              backgroundColor: _isActive ? cs.error : cs.primary,
              foregroundColor: _isActive ? cs.onError : cs.onPrimary,
            ),
            icon: Icon(_isActive ? Icons.stop : Icons.usb),
            label: Text(_isActive ? 'Stop USB Stream' : 'Start USB Stream'),
          ),
        ],
      ),
    );
  }
}

class _StatItem extends StatelessWidget {
  final String label;
  final String value;

  const _StatItem({required this.label, required this.value});

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(label, style: Theme.of(context).textTheme.labelSmall),
        Text(value, style: Theme.of(context).textTheme.titleMedium),
      ],
    );
  }
}
