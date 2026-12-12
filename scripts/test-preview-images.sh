#!/usr/bin/env bash
# Opt-in Docker qualification. Builds only generated synthetic contexts. Run after mvn verify.
set -euo pipefail
cd "$(dirname "$0")/.."
tmp="$(mktemp -d)"
image='' container=''
cleanup() {
  if [[ -n "$container" ]]; then docker rm -f "$container" >/dev/null; fi
  if [[ -n "$image" ]]; then docker image rm "$image" >/dev/null; fi
  rm -rf "$tmp"
}
trap cleanup EXIT
classpath=$(python3 - <<'PY'
import glob, xml.etree.ElementTree as ET
report = glob.glob("target/surefire-reports/TEST-*PreviewRuntimeIdentityTest.xml")[0]
print(ET.parse(report).find('.//property[@name="java.class.path"]').get("value"))
PY
)
cat > "$tmp/Render.java" <<'JAVA'
package com.navneet.executespec.deployment.preview;

import java.nio.file.*;

class Render {
  public static void main(String[] args) throws Exception {
    var props = new PreviewProperties();
    props.getInteractive().setMcpInspectorEnabled(true);
    var generator = new DevDockerfileGenerator(props);
    Path root = Path.of(args[0]);
    for (String key : new String[]{"STATIC_HTML-default", "STATIC_HTML-cloud", "NODE_BACKEND-cli",
        "NODE_BACKEND-mcp", "NODE_BACKEND-cloud", "PYTHON-mcp", "PYTHON-cloud", "PYTHON-cli"}) {
      var parts = key.split("-");
      var type = PreviewProjectType.valueOf(parts[0]);
      Path dir = Files.createDirectory(root.resolve(key));
      Files.writeString(dir.resolve("index.html"),"fixture");
      if (type == PreviewProjectType.NODE_BACKEND) {
        Files.writeString(dir.resolve("index.js"),"require('http').createServer((_,r)=>r.end('fixture')).listen(8080);");
        Files.writeString(dir.resolve("package.json"),"{\"name\":\"fixture\",\"scripts\":{\"start\":\"node index.js\"}}");
      }
      if (type == PreviewProjectType.PYTHON)
        Files.writeString(dir.resolve("main.py"),"from http.server import HTTPServer,SimpleHTTPRequestHandler\nHTTPServer(('0.0.0.0',8080),SimpleHTTPRequestHandler).serve_forever()\n");
      var recipe = switch(parts[1]) {
        case "cloud" -> generator.generateForCloudRun(type,dir);
        case "cli" -> generator.generate(type,dir,PreviewMode.CLI_TERMINAL);
        case "mcp" -> generator.generate(type,dir,PreviewMode.MCP_INSPECTOR);
        default -> generator.generate(type,dir);
      };
      Files.writeString(dir.resolve("Dockerfile"),recipe);
    }
  }
}
JAVA
java -cp "$classpath" "$tmp/Render.java" "$tmp"
for context in "$tmp"/*/; do
  image="executespec-preview-test:fixture-$$-$RANDOM"
  docker build -q -t "$image" "$context" >/dev/null
  container="$(docker run -d --network=none --cap-drop=ALL --security-opt=no-new-privileges "$image")"
  for tick in {1..30}; do
    if docker exec "$container" sh -ec 'test "$(id -u)" -gt 0; grep -q ":1F90 .* 0A " /proc/net/tcp /proc/net/tcp6'; then
      break
    fi
    [[ "$tick" -lt 30 && "$(docker inspect -f '{{.State.Running}}' "$container")" == true ]] || exit 1
    sleep 1
  done
  docker stop -t 5 "$container" >/dev/null
  docker rm "$container" >/dev/null
  container=""
  docker image rm "$image" >/dev/null
  image=""
  echo "Passed $(basename "$context")"
done
