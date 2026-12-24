FROM python:3.12-slim
WORKDIR /srv
COPY requirements.txt .
RUN pip install --no-cache-dir -q -r requirements.txt
# The embedding model is baked into the image, so that a run needs no network and no API key.
COPY embed.py ./
RUN python -c "import embed; embed.model()" && chmod -R a+rX /models
ENV HF_HUB_OFFLINE=1
COPY *.py ./
COPY --from=guard pod_guard ./pod_guard
USER 10001
# Kept-alive connections must outlive the caller's (30s in Java), even when a scenario delays the replies: a server
# that closes first leaves the caller sending on a closed connection.
CMD ["uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8000", "--timeout-keep-alive", "75", \
     "--log-level", "warning"]
