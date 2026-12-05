import 'dart:async';
import 'dart:convert';
import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;
import '../../../auth/auth_service.dart';

/// Standalone Firebase Realtime Database Client for Child Mobile Application
class RtdbClientService {
  final String databaseUrl;
  final http.Client _httpClient;

  RtdbClientService({
    this.databaseUrl = 'https://kidguard-3b499-default-rtdb.asia-southeast1.firebasedatabase.app',
    http.Client? httpClient,
  }) : _httpClient = httpClient ?? http.Client();

  Future<Map<String, String>> _authHeaders() async {
    final user = await AuthService().ensureAuthenticatedUser();
    final token = await user.getIdToken();
    if (token == null || token.isEmpty) {
      throw StateError('Firebase Auth did not provide an ID token for RTDB access.');
    }
    return {
      'Content-Type': 'application/json',
      'Authorization': 'Bearer $token',
    };
  }

  /// Updates or writes data at a specific path under Firebase RTDB
  Future<bool> updatePath(String path, Map<String, dynamic> data) async {
    try {
      final cleanPath = path.startsWith('/') ? path.substring(1) : path;
      final uri = Uri.parse('$databaseUrl/$cleanPath.json');
      
      final response = await _httpClient.patch(
        uri,
        headers: await _authHeaders(),
        body: jsonEncode(data),
      );

      return response.statusCode >= 200 && response.statusCode < 300;
    } catch (e) {
      debugPrint('RTDB authenticated update failed: $e');
      return false;
    }
  }

  /// Sets / overwrites data at a specific path under Firebase RTDB
  Future<bool> setPath(String path, dynamic data) async {
    try {
      final cleanPath = path.startsWith('/') ? path.substring(1) : path;
      final uri = Uri.parse('$databaseUrl/$cleanPath.json');
      
      final response = await _httpClient.put(
        uri,
        headers: await _authHeaders(),
        body: jsonEncode(data),
      );

      return response.statusCode >= 200 && response.statusCode < 300;
    } catch (e) {
      debugPrint('RTDB authenticated write failed: $e');
      return false;
    }
  }

  /// Reads data from a specific path under Firebase RTDB
  Future<dynamic> getPath(String path, {Map<String, String>? queryParams}) async {
    try {
      final cleanPath = path.startsWith('/') ? path.substring(1) : path;
      var urlStr = '$databaseUrl/$cleanPath.json';
      
      if (queryParams != null && queryParams.isNotEmpty) {
        final query = queryParams.entries
            .map((e) => '${e.key}=${Uri.encodeComponent('"${e.value}"')}')
            .join('&');
        urlStr += '?$query';
      }

      final uri = Uri.parse(urlStr);
      final response = await _httpClient.get(uri, headers: await _authHeaders());
      
      if (response.statusCode >= 200 && response.statusCode < 300) {
        return jsonDecode(response.body);
      }
      return null;
    } catch (e) {
      debugPrint('RTDB authenticated read failed: $e');
      return null;
    }
  }

  /// Deletes data at a specific path under Firebase RTDB
  Future<bool> deletePath(String path) async {
    try {
      final cleanPath = path.startsWith('/') ? path.substring(1) : path;
      final uri = Uri.parse('$databaseUrl/$cleanPath.json');
      
      final response = await _httpClient.delete(uri, headers: await _authHeaders());
      return response.statusCode >= 200 && response.statusCode < 300;
    } catch (e) {
      debugPrint('RTDB authenticated delete failed: $e');
      return false;
    }
  }

  void dispose() {
    _httpClient.close();
  }
}
