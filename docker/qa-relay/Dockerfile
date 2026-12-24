FROM python:3.11-slim
COPY --chmod=0444 relay.py /relay.py
USER 1000:1001
CMD ["python","-B","-u","/relay.py"]
