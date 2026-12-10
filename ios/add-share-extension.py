"""Run after `tauri ios init`: adds the Share extension target to the generated xcodegen spec."""
import sys, yaml
p = "src-tauri/gen/apple/project.yml"
y = yaml.safe_load(open(p))
app = next(iter(y["targets"]))
y["targets"]["SkimShare"] = {
    "type": "app-extension", "platform": "iOS",
    "sources": [{"path": "../../../ios/ShareExtension"}],
    "settings": {"base": {
        "PRODUCT_BUNDLE_IDENTIFIER": "app.skim.reader.share",
        "INFOPLIST_FILE": "../../../ios/ShareExtension/Info.plist",
        "GENERATE_INFOPLIST_FILE": "NO"}},
}
y["targets"][app].setdefault("dependencies", []).append({"target": "SkimShare", "embed": True})
yaml.safe_dump(y, open(p, "w"), sort_keys=False)
print("added SkimShare to", app, file=sys.stderr)
