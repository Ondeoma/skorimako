package skorimako.api

import cats.effect.IO
import doobie.Transactor
import munit.CatsEffectSuite
import sbirds.db.{Database, DbConfig}

/** DB を使うテストの接続（TEST_DATABASE_URL がなければ飛ばす. 例: jdbc:postgresql://localhost:54383/skorimako_test）。 */
object TestDb {

  val config: Option[DbConfig] = sys.env.get("TEST_DATABASE_URL").map(url =>
    DbConfig(
      url,
      sys.env.getOrElse("TEST_DATABASE_USER", "skorimako"),
      sys.env.getOrElse("TEST_DATABASE_PASSWORD", "skorimako")
    )
  )

  /** 移し替えを当ててから、トランザクターを渡す。 */
  def use(suite: CatsEffectSuite)(f: Transactor[IO] => IO[Unit]): IO[Unit] = {
    suite.assume(config.isDefined, "TEST_DATABASE_URL がない")
    Database.migrate(config.get) *> Database.transactor(config.get, telemetry = false).use(f)
  }
}
