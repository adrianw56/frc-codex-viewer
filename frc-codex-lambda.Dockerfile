FROM public.ecr.aws/lambda/python:3.15.2026.12.16.14

RUN mkdir /tmp/_HTTP_CACHE && chown nobody:nobody /tmp/_HTTP_CACHE
COPY --chown=nobody _HTTP_CACHE /tmp/_HTTP_CACHE

# Copy requirements.txt
COPY requirements.txt ${LAMBDA_TASK_ROOT}

# Install the specified packages
RUN pip install -r requirements.txt

# Pre-seed HTTP cache with Arelle's bundled XBRL schemas so rebuilds and AWS Lambda cold starts don't hammer www.xbrl.org
RUN python3 -c "import arelle, os, shutil; src = os.path.join(os.path.dirname(arelle.__file__), 'resources', 'cache'); shutil.copytree(src, '/tmp/_HTTP_CACHE', dirs_exist_ok=True); shutil.copytree(src, os.path.join(os.environ['LAMBDA_TASK_ROOT'], '_http_cache_seed'), dirs_exist_ok=True)" \
    && chown -R nobody:nobody /tmp/_HTTP_CACHE ${LAMBDA_TASK_ROOT}/_http_cache_seed

# Copy function code
COPY processor ${LAMBDA_TASK_ROOT}/processor
COPY lambda_function.py ${LAMBDA_TASK_ROOT}

USER nobody

# Set the CMD to your handler (could also be done as a parameter override outside of the Dockerfile)
CMD [ "lambda_function.lambda_handler" ]
