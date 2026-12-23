// Run from the patched Kuchie root after tool/bootstrap.
import 'package:pub_semver/pub_semver.dart';
import '../lib/src/constants/urls.dart';

void main() {
  const repository = 'ApostolElite/mihon-exmanga';
  const project = 'https://github.com/$repository';
  const version = String.fromEnvironment('KUCHIE_FORK_VERSION');
  final installed = Version.parse(version);
  if (KuchieLinks.latestReleaseApi !=
          'https://api.github.com/repos/$repository/releases/latest' ||
      KuchieLinks.releaseNotes != '$project/releases/latest' ||
      KuchieLinks.project != project ||
      installed.build.isEmpty ||
      Version.parse('2.6.0+1005') <= Version.parse('2.6.0+1004') ||
      Version.parse('2.6.1+1006') <= Version.parse('2.6.0+1005')) {
    throw StateError('Invalid update configuration');
  }
  print('Kuchie $version uses ${KuchieLinks.latestReleaseApi}');
}
