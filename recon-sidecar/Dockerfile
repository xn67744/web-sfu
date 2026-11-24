# GPU sidecar for real-time 3D reconstruction.
#
#   docker build -t recon-sidecar:latest .
#   docker run --gpus all -p 9200:9200 \
#     -v /srv/recon/models:/models:ro \
#     -e RECON_RECONSTRUCTOR__KIND=mast3r_slam \
#     recon-sidecar:latest
#
# The numpy renderer works everywhere; add `reconstructor.kind=mast3r_slam|vggt_window` once the
# weights are mounted and PyTorch can see the GPU.
FROM nvidia/cuda:12.4.1-cudnn-runtime-ubuntu24.04

ENV DEBIAN_FRONTEND=noninteractive \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1

RUN apt-get update && apt-get install -y --no-install-recommends \
        python3.12 python3.12-venv ffmpeg \
        libgl1 libegl1 libglib2.0-0 \
    && rm -rf /var/lib/apt/lists/*

RUN python3.12 -m venv /opt/venv
ENV PATH=/opt/venv/bin:$PATH

WORKDIR /app

COPY pyproject.toml README.md ./
COPY src ./src
COPY config.yaml ./

# CUDA wheels first so `pip install -e .` reuses them instead of pulling the CPU build.
RUN pip install --upgrade pip \
    && pip install --index-url https://download.pytorch.org/whl/cu124 torch==2.5.1 \
    && pip install -e .

ENV RECON_CONFIG=/app/config.yaml

EXPOSE 9200

HEALTHCHECK --interval=15s --timeout=5s --start-period=40s \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:9200/healthz', timeout=3)"

CMD ["python", "-m", "recon.main"]
