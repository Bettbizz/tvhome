# Bizzfy TV AI DJ brain (see app.py). Runs on a free Hugging Face Space (Docker), or anywhere with Docker.
FROM python:3.11-slim
RUN apt-get update && apt-get install -y --no-install-recommends libsndfile1 ffmpeg && rm -rf /var/lib/apt/lists/*
# Hugging Face runs the container as user 1000; numba (used by librosa) needs a writable cache
RUN useradd -m -u 1000 user
ENV NUMBA_CACHE_DIR=/tmp/numba HOME=/home/user
WORKDIR /home/user/app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY app.py .
USER user
EXPOSE 7860
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "7860"]
