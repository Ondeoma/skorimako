package skorimako.api

import cats.effect.*
import skorimako.core.*
import skorimako.engine.*
import sbirds.shared.AppError

/**
 * 取り込みの入口（HTTP・gRPC・remote write で共通）: 認証・書き込めるストリームかの確認・変換と上限を当ててからバッファに入れる。
 * onIngested は受け付けた行（変換の後）を渡す先（エラーの集約の待ち行列。すぐ戻るもの）。
 */
final class IngestService(ingester: Ingester,
                          transform: Transform,
                          acl: Acl,
                          onIngested: (String, Batch) => IO[Unit] = (_, _) => IO.unit) {

  /** 取り込める人か（キーがなければ missing、ingest か write のスコープがなければ IngestScopeRequired）。 */
  def authorize(s: Option[AuthSession],
                missing: ErrorCode = ErrorCode.IngestApiKeyRequired): Either[AppError, AuthSession] =
    s match {
      case None => Left(AppError(missing))
      case Some(x) if !x.canIngest => Left(AppError(ErrorCode.IngestScopeRequired))
      case Some(x) => Right(x)
    }

  /** 認証した人の取り込み。閲覧を制限したストリームには、そのグループの人（と管理者）のキーだけが書ける。 */
  def ingestAs(s: AuthSession, streamType: String, batch: Batch): IO[Either[AppError, Int]] =
    acl.firstHidden(s.viewer, streamType, batch.rows.keys).flatMap {
      case Some(name) => IO.pure(Left(AppError(ErrorCode.IngestStreamForbidden, Some(s"ストリーム $name には書き込めません"))))
      case None => ingest(streamType, batch)
    }

  /** 取り込む（RUM・自己監視など、認証の済んだ入口から）。たまりすぎていたら 503。 */
  def ingest(streamType: String, batch: Batch): IO[Either[AppError, Int]] =
    transform(streamType, batch).flatMap {
      case Left(r) => IO.pure(Left(r))
      case Right(b) =>
        ingester.ingest(streamType, b).map(_.left.map(AppError(ErrorCode.IngestBufferFull, _))).flatTap {
          case Right(_) => onIngested(streamType, b)
          case Left(_) => IO.unit
        }
    }
}
