package main

import (
	"context"
	"fmt"
	"os"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/service/sqs"
)

func main() {
	ctx := context.Background()
	cfg, err := config.LoadDefaultConfig(ctx, config.WithRegion("us-east-1"),
		config.WithCredentialsProvider(aws.CredentialsProviderFunc(func(context.Context) (aws.Credentials, error) {
			return aws.Credentials{AccessKeyID: "test", SecretAccessKey: "test"}, nil
		})))
	if err != nil { fmt.Println("cfg", err); os.Exit(1) }
	cl := sqs.NewFromConfig(cfg, func(o *sqs.Options) { o.BaseEndpoint = aws.String("https://127.0.0.1:9297") })
	out, err := cl.ListQueues(ctx, &sqs.ListQueuesInput{})
	if err != nil { fmt.Println("ERR", err); os.Exit(1) }
	fmt.Println("go sdk ListQueues:", out.QueueUrls)
}
