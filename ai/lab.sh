#!/bin/bash
set -x
mkdir -p ai-out
for r in ishine/LLVC 9exa/LLVC tripathiarpan20/LLVC; do git -c http.extraheader= clone --depth 1 https://github.com/$r llvc && echo "cloned $r" && break; done
ls -la llvc llvc/experiments | tee ai-out/listing.txt
cp llvc/LICENSE llvc/infer.py llvc/model.py llvc/cached_convnet.py llvc/download_models.py llvc/utils.py llvc/requirements.txt ai-out/ 2>/dev/null
find llvc/experiments -name "*.json" | head -20 >> ai-out/listing.txt
pip install -q huggingface_hub
python - <<'PY' >> ai-out/listing.txt
from huggingface_hub import list_repo_files, HfApi
for f in HfApi().list_repo_tree("KoeAI/llvc_models", recursive=True):
    print(getattr(f, "path", f), getattr(f, "size", ""))
PY
