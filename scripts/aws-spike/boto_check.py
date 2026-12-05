import boto3, os
c = boto3.client("sqs")
u = c.create_queue(QueueName="spike-boto")["QueueUrl"]
c.send_message(QueueUrl=u, MessageBody="boto-ok")
print("boto3 sqs receive:", c.receive_message(QueueUrl=u)["Messages"][0]["Body"])
s3 = boto3.client("s3"); s3.create_bucket(Bucket="spike-boto-bkt")
s3.put_object(Bucket="spike-boto-bkt", Key="k", Body=b"boto-s3")
print("boto3 s3 get:", s3.get_object(Bucket="spike-boto-bkt", Key="k")["Body"].read().decode())
